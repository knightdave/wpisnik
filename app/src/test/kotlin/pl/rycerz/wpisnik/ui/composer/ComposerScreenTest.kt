package pl.rycerz.wpisnik.ui.composer

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.SendOutcome
import pl.rycerz.wpisnik.ui.assertInsidePanel
import pl.rycerz.wpisnik.ui.assertNamedDialog
import pl.rycerz.wpisnik.ui.assertSharedDialog
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.parts.textLayout
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.ui.windowShot
import pl.rycerz.wpisnik.workedExample
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val POST = "src/content/post"
private const val NOTES = "src/content/notes"
private const val FERRY = "Prom spóźnił się dwie godziny. Siedzimy na nabrzeżu, jemy **czereśnie z papierowej torby** i nikt się " +
    "nigdzie nie spieszy."
private const val FERRY_TITLE = "Prom spóźnił się dwie godziny"
private const val FOG = "Fog on the pass this morning. We waited an hour with tea from the flask, then the road simply appeared."
private const val FOG_TITLE = "Fog on the pass this morning"
private const val TYRE_TITLE = "Three days on the coast road, one flat tyre"
private const val LONG_TITLE = "Three days on the coast road, one flat tyre and a very patient shopkeeper"

/** The writing state: a heading, bold, a link and the hashtag block being typed, so every style of D.11 is on the page. */
private const val WRITING = "$FERRY\n\n## Rozkład\n\nNowy jest na [stronie przystani](https://example.org/rozklad).\n\n#podroz #wybrzeze #pr"

/** Lets every edit through: the screen tests that do not need the view model's freeze. */
private val open = object : InputTransformation {
    override fun TextFieldBuffer.transformInput() = Unit
}

/** A hardware key as a phone's key map reads it: a key pressed with Ctrl types no character (Robolectric's map ignores Ctrl). */
private class HardwareKey(time: Long, action: Int, code: Int, meta: Int) : KeyEvent(time, time, action, code, 0, meta) {
    override fun getUnicodeChar(): Int = if (isCtrlPressed) 0 else super.getUnicodeChar()
}

private const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
private const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON

/** An outbox whose calls can be held and whose answers are set by the test. */
private class HeldOutbox : ComposerOutbox {
    @Volatile var hold: CountDownLatch? = null
    @Volatile var saveFails = false
    @Volatile var answer: SendOutcome = SendOutcome.NoAuthor

    override fun saveDraft(id: String?, draft: PostDraft): String? {
        hold?.await(30, TimeUnit.SECONDS)
        return if (saveFails) null else id ?: "draft-1"
    }

    override fun send(id: String, draft: PostDraft): SendOutcome {
        hold?.await(30, TimeUnit.SECONDS)
        return answer
    }

    override fun discard(id: String) = true
    override fun draft(id: String): PostDraft? = null
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ComposerScreenTest {
    @get:Rule val rule = createComposeRule()

    private val base = ComposerState(
        loaded = true, folders = listOf(POST, NOTES), folder = POST, folderKnown = true, languageShown = true,
        languages = listOf("en", "pl"), language = "en", visibilityShown = true, draftAllowed = true, draft = false,
        titleLimit = 60, hasDescription = true, autoTitle = "", autoDescription = "", fieldsOpen = false, errors = emptyMap(),
        canSend = false, busy = null, suggestions = emptyList(), author = null, message = null, closed = false,
    )
    private val polish = base.copy(
        folders = listOf("src/content/wpisy", "src/content/notatki"), folder = "src/content/wpisy", language = "pl",
        autoTitle = FERRY_TITLE, canSend = true,
    )
    private val writing = base.copy(language = "pl", autoTitle = FERRY_TITLE, canSend = true, suggestions = listOf("prom", "przystan", "prowiant"))

    private fun field(text: String = "") = TextFieldState(text, TextRange(text.length))

    // Empty title and description fields for the tests that do not type into them.
    private val noTitle = field()
    private val noDescription = field()

    private var colors: ColorScheme? = null
    private lateinit var view: View
    private val calls = mutableListOf<String>()

    @Composable
    private fun Screen(
        state: ComposerState,
        text: TextFieldState,
        title: TextFieldState = noTitle,
        description: TextFieldState = noDescription,
        gate: InputTransformation = open,
    ) {
        colors = MaterialTheme.colorScheme
        view = LocalView.current
        ComposerScreen(
            state, text, title, description, gate,
            onClose = { calls += "close" },
            onFolder = { calls += "folder:$it" },
            onLanguage = { calls += "language:$it" },
            onDraft = { calls += "draft:$it" },
            onToggleFields = { calls += "toggle" },
            onSuggestion = { calls += "tag:$it" },
            onSend = { calls += "send" },
            onAuthorSave = { name, email -> calls += "author:$name:$email" },
            onAuthorDismiss = { calls += "dismiss" },
            onMessageShown = { calls += "shown" },
            onRetrySave = { calls += "retry" },
        )
    }


    private fun setScreen(state: ComposerState, text: TextFieldState, title: TextFieldState = noTitle, description: TextFieldState = noDescription) =
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, text, title, description) } }

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = false)
    private fun bounds(interaction: SemanticsNodeInteraction): Rect = interaction.fetchSemanticsNode().boundsInRoot
    private fun dp(value: Float) = value * rule.onRoot().fetchSemanticsNode().layoutInfo.density.density

    // ---- The 14 goldens (look-composer.html) ----

    @Test fun goldenEmpty() = rule.shot("composer-empty") { Screen(base, field()) }

    @Test fun goldenWriting() = rule.shot("composer-writing") { Screen(writing, field(WRITING)) }

    @Test fun goldenWritingDark() = rule.shot("composer-writing-dark", dark = true) {
        Screen(writing.copy(suggestions = emptyList()), field("$FERRY\n\n#podroz #wybrzeze #prom"))
    }

    @Test fun goldenFolderMenu() {
        setScreen(base.copy(autoTitle = FOG_TITLE, canSend = true), field(FOG))
        rule.target("Folder: post").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText(NOTES).assertIsDisplayed()
        rule.captureWindows("composer-folder-menu")
    }

    @Test fun goldenFieldsOpen() = rule.shot("composer-fields-open") {
        Screen(
            base.copy(
                fieldsOpen = true, autoTitle = TYRE_TITLE, canSend = true,
                autoDescription = "The tyre gave up outside a village with one shop and no garage. The shop sold bread, nails and " +
                    "patches, so we stayed for tea and a long talk about the weather on the coast road.",
            ),
            field("## The tyre\n\nIt gave up outside a village with one shop and no garage. The shop sold bread, nails and *patches*.\n\n#travel #coast"),
            title = field(TYRE_TITLE),
        )
    }

    @Test fun goldenDraft() = rule.shot("composer-draft") {
        Screen(
            base.copy(draft = true, canSend = true, autoTitle = "A phone, a folding keyboard and a paper notebook for the days when even"),
            field("A phone, a folding keyboard and a paper notebook for the days when even that is too much.\n\nThe list is short on purpose.\n\n#travel #tools"),
            title = field("What I pack for a week without a laptop"),
        )
    }

    @Test fun goldenVisibilityMenu() {
        setScreen(base.copy(folder = NOTES, draftAllowed = false, autoTitle = FOG_TITLE, canSend = true), field(FOG))
        rule.target("Visibility: Public").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("A draft would be published here").assertIsDisplayed()
        rule.captureWindows("composer-visibility-menu")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPolish() = rule.shot("composer-pl") { Screen(polish, field("$FERRY\n\n#podroz #wybrzeze")) }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPolishLongFolder() = rule.shot("composer-pl-long-folder") {
        Screen(polish.copy(folders = listOf("src/content/mikroblog", "src/content/wpisy"), folder = "src/content/mikroblog"), field("$FERRY\n\n#podroz #wybrzeze"))
    }

    @Test fun goldenAuthorDialog() = rule.windowShot("composer-author-dialog", hasTestTag("author-name")) {
        Screen(base.copy(autoTitle = FOG_TITLE, author = AuthorAsk(1, saving = false, failed = false)), field(FOG))
    }

    @Test fun goldenTitleTooLong() = rule.shot("composer-title-too-long") {
        Screen(
            base.copy(
                fieldsOpen = true, errors = mapOf(ComposerField.Title to FieldError.TitleTooLong(60, LONG_TITLE.length)),
                autoTitle = "The tyre gave up outside a village with one shop and no garage",
                autoDescription = "The tyre gave up outside a village with one shop and no garage.",
            ),
            field("The tyre gave up outside a village with one shop and no garage."),
            title = field(LONG_TITLE),
        )
    }

    @Test fun goldenSendFailed() = rule.shot("composer-send-failed") {
        Screen(base.copy(autoTitle = FOG_TITLE, canSend = true, message = ComposerMessage.SendFailed), field(FOG))
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPolishLarge() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("composer-pl-large") { Screen(polish.copy(draft = true), field(FERRY)) }
    }

    @Test @Config(qualifiers = "pl-w360dp-h400dp-xhdpi")
    fun goldenPolishLargeShort() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("composer-pl-large-short") { Screen(polish.copy(draft = true), field("Prom spóźnił się dwie godziny.")) }
    }

    // ---- Semantics (R8) ----

    /**
     * E.2's reading order: Close, folder, language, visibility, title line, the text, suggestions, Send. Nothing sets a
     * traversal index, no traversal group splits the sequence, and the nodes stand in reading order on the screen (rows
     * top to bottom, left to right within a row), which is the order the accessibility services are given.
     */
    @Test fun traversalOrderMatchesE2() {
        setScreen(writing, field(WRITING))
        val expected = listOf(
            rule.target("Close"), rule.target("Folder: post"), rule.target("Language: PL"), rule.target("Visibility: Public"),
            node("composer-title-line"), node("composer-text"), rule.target("#prom"), rule.target("#przystan"),
            rule.target("#prowiant"), rule.target("Send"),
        ).map { it.fetchSemanticsNode() }
        val all = rule.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true).fetchSemanticsNodes()
        for (n in all) assertFalse("node ${n.id} sets a traversal index", SemanticsProperties.TraversalIndex in n.config)
        for (group in all.filter { it.config.getOrNull(SemanticsProperties.IsTraversalGroup) == true }) {
            val inside = expected.indices.filter { i -> generateSequence(expected[i]) { it.parent }.any { it.id == group.id } }
            if (inside.isNotEmpty()) assertEquals("group ${group.id} holds a run of the order", (inside.first()..inside.last()).toList(), inside)
        }
        expected.zipWithNext().forEach { (a, b) ->
            val sameRow = b.boundsInRoot.top < a.boundsInRoot.bottom && a.boundsInRoot.top < b.boundsInRoot.bottom
            assertTrue(
                "${a.boundsInRoot} then ${b.boundsInRoot}",
                if (sameRow) b.boundsInRoot.left >= a.boundsInRoot.right - 0.5f else b.boundsInRoot.top >= a.boundsInRoot.bottom - 0.5f,
            )
        }
    }

    @Test fun titleLineIsOneButtonWithItsState() {
        val title = field()
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG), title = title) } }
        val line = node("composer-title-line")
        val config = line.fetchSemanticsNode().config
        assertEquals(Role.Button, config[SemanticsProperties.Role])
        assertEquals("Title and description", config[SemanticsActions.OnClick].label)
        assertEquals("automatic", config[SemanticsProperties.StateDescription])
        assertEquals(listOf("Title", FOG_TITLE), config[SemanticsProperties.Text].map { it.text })
        rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true).assertCountEquals(0)
        line.assertTarget48().performClick()
        assertEquals(listOf("toggle"), calls)
        // With no text yet it says where the title will come from.
        rule.runOnIdle { state = base }
        assertEquals(listOf("Title", "From the first sentence"), line.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
        // A typed title has no "automatic" state, and its preview is in the text colour.
        rule.runOnIdle { title.edit { append("What I pack") } }
        val typed = line.fetchSemanticsNode().config
        assertNull(typed.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(listOf("Title", "What I pack"), typed[SemanticsProperties.Text].map { it.text })
        val preview = rule.onNode(hasText("What I pack") and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true)
        assertEquals(colors!!.onSurface, preview.textLayout().layoutInput.style.color)
    }

    @Test fun chevronIsFortyEightDpWhenOpen() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.onAllNodes(hasContentDescription("Hide title and description")).assertCountEquals(0)
        rule.runOnIdle { state = state.copy(fieldsOpen = true) }
        rule.target("Hide title and description").assertTarget48().performClick()
        assertEquals(listOf("toggle"), calls)
        // While a block is marked the blocks stay open: no chevron.
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Description to FieldError.Required)) }
        rule.onAllNodes(hasContentDescription("Hide title and description")).assertCountEquals(0)
    }

    @Test fun everyControlIsFortyEightDp() {
        var state by mutableStateOf(writing)
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(WRITING)) } }
        fun checkAll(): Int {
            val nodes = rule.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            for (i in nodes.indices) {
                val n = rule.onAllNodes(hasClickAction())[i]
                val label = n.fetchSemanticsNode().let { it.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?: it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text } ?: it.config.getOrNull(SemanticsProperties.EditableText) }
                assertNotNull("node ${n.fetchSemanticsNode().id} has a label", label)
                n.assertTarget48()
            }
            return nodes.size
        }
        // Close, folder, two chips, the title line, the text, three suggestions, Send.
        assertEquals(10, checkAll())
        rule.runOnIdle { state = writing.copy(suggestions = emptyList(), fieldsOpen = true, draft = true) }
        // Close, folder, two chips, the chevron, title, description, the text, Send.
        assertEquals(9, checkAll())
        for (menu in listOf("Folder: post", "Language: PL", "Visibility: Draft")) {
            rule.target(menu).performClick()
            val items = rule.onAllNodes(hasClickAction() and hasAnyAncestor(isPopup()))
            val count = items.fetchSemanticsNodes().size
            assertTrue("$menu has items", count >= 2)
            for (i in 0 until count) items[i].assertTarget48()
            items[0].performClick()
        }
    }

    @Test fun bottomRowHoldsOnlySend() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE, canSend = true))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        for ((s, label) in listOf(
            state to "Send", state.copy(draft = true) to "Send as draft", state.copy(busy = Busy.Sending) to "Send",
            state.copy(canSend = false) to "Send",
        )) {
            rule.runOnIdle { state = s }
            val inRow = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag("composer-bottom"))).fetchSemanticsNodes()
            assertEquals(1, inRow.size)
            assertEquals(listOf(label), inRow.single().config[SemanticsProperties.Text].map { it.text })
            // The row's node is its content, inside the 4 dp padding above and below.
            val row = bounds(node("composer-bottom"))
            val send = inRow.single().boundsInRoot
            assertEquals("Send stands 12 dp from the right edge", bounds(rule.onRoot()).right - dp(12f), send.right, 1f)
            assertEquals("Send is centred in the row", row.center.y, send.center.y, 1f)
            assertEquals("the row is 56 dp high with its padding", dp(56f), row.height + dp(8f), 1f)
        }
    }

    @Test fun menuCurrentItemIsSelected() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        fun selection(): Map<String, Boolean> = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected) and hasAnyAncestor(isPopup()))
            .fetchSemanticsNodes().associate { n ->
                n.config[SemanticsProperties.Text].first().text to n.config[SemanticsProperties.Selected]
            }
        rule.target("Folder: post").performClick()
        assertEquals(mapOf(POST to true, NOTES to false), selection())
        rule.onNode(hasText(NOTES) and hasClickAction()).performClick()
        rule.target("Language: EN").performClick()
        assertEquals(mapOf("EN" to true, "PL" to false), selection())
        rule.onNode(hasText("PL") and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
        rule.target("Visibility: Public").performClick()
        assertEquals(mapOf("Public" to true, "Draft" to false), selection())
        rule.onNode(hasText("Draft") and hasClickAction() and hasAnyAncestor(isPopup())).assertIsEnabled().performClick()
        assertEquals(listOf("folder:$NOTES", "language:pl", "draft:true"), calls)
        // Where the folder has no draft rule, Draft is there but disabled, and says why in the muted text colour.
        rule.runOnIdle { state = state.copy(draftAllowed = false) }
        rule.target("Visibility: Public").performClick()
        rule.onNode(hasText("Draft", substring = true) and hasClickAction() and hasAnyAncestor(isPopup())).assertIsNotEnabled()
        val why = rule.onNode(hasText("A draft would be published here") and hasAnyAncestor(isPopup()), useUnmergedTree = true)
        assertEquals(colors!!.onSurfaceVariant, why.textLayout().layoutInput.style.color)
    }

    @Test fun sendStateNamesTheMarkedField() {
        var state by mutableStateOf(base.copy(errors = mapOf(ComposerField.Title to FieldError.TitleTooLong(60, 73)), fieldsOpen = true))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field("The tyre gave up."), title = field(LONG_TITLE)) } }
        val send = rule.target("Send")
        send.assertIsNotEnabled()
        assertEquals("Title: Your site allows 60 characters.", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Description to FieldError.Required)) }
        assertEquals("Description: Your site needs this field.", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Language to FieldError.Required), fieldsOpen = false) }
        assertEquals("Language: Your site needs this field.", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.runOnIdle { state = state.copy(errors = emptyMap(), canSend = true) }
        send.assertIsEnabled()
        assertNull(send.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
    }

    // ---- The header (D.9) ----

    /** One line when the language chip stands beside Close, two when it stands under it. */
    private fun headerLines(close: String = "Close", language: String = "Language"): Int {
        val closeBounds = bounds(rule.target(close))
        val chip = bounds(rule.onNode(hasClickAction() and hasContentDescription(language, substring = true)))
        return if (chip.top >= closeBounds.bottom - 0.5f) 2 else 1
    }

    /** Polish keeps one line with `wpisy` and wraps with `mikroblog`; then the chips start 16 dp from the left edge. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun headerWrapsAtTheMeasuredWidths() {
        var state by mutableStateOf(polish)
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FERRY)) } }
        assertEquals(1, headerLines("Zamknij", "Język"))
        assertEquals(dp(56f), bounds(node("composer-header")).height, 1f)
        rule.runOnIdle { state = polish.copy(folders = listOf("src/content/mikroblog", "src/content/wpisy"), folder = "src/content/mikroblog") }
        assertEquals(2, headerLines("Zamknij", "Język"))
        assertEquals("two lines of 48 dp", dp(96f), bounds(node("composer-header")).height, 1f)
        assertEquals("the chips start 16 dp from the left", dp(16f), bounds(rule.target("Język: PL")).left, 1f)
    }

    /** English keeps one line with a short folder name and wraps from about twelve letters. */
    @Test fun headerWrapsInEnglishFromAboutTwelveLetters() {
        var state by mutableStateOf(base)
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        assertEquals(1, headerLines())
        rule.runOnIdle { state = base.copy(folders = listOf("src/content/travelnotes", POST), folder = "src/content/travelnotes") }
        assertEquals("eleven letters", 1, headerLines())
        rule.runOnIdle { state = base.copy(folders = listOf("src/content/microjournals", POST), folder = "src/content/microjournals") }
        assertEquals("thirteen letters", 2, headerLines())
    }

    /** Polish wraps from font scale 1.3 even with a short folder name. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun headerWrapsInPolishAtFontScaleOnePointThree() {
        RuntimeEnvironment.setFontScale(1.3f)
        setScreen(polish, field(FERRY))
        assertEquals(2, headerLines("Zamknij", "Język"))
    }

    @Test fun rootFolderShowsSlash() {
        setScreen(base.copy(folders = listOf("", NOTES), folder = ""), field(FOG))
        val button = rule.target("Folder: /")
        rule.onNode(hasText("/") and hasAnyAncestor(hasContentDescription("Folder: /")), useUnmergedTree = true).assertIsDisplayed()
        button.performClick()
        rule.onNode(hasText("/") and hasAnyAncestor(isPopup()) and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
            .assertIsDisplayed()
    }

    @Test fun folderButtonOnlyWithAChoice() {
        var state by mutableStateOf(base.copy(folders = listOf(POST)))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.onAllNodes(hasContentDescription("Folder:", substring = true)).assertCountEquals(0)
        // A draft whose folder is no longer listed can still be moved by hand.
        rule.runOnIdle { state = state.copy(folder = "src/content/gone", folderKnown = false) }
        rule.target("Folder: gone").assertTarget48()
    }

    @Test fun chipsSayTheirState() {
        var state by mutableStateOf(base.copy(language = "pl"))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.target("Language: PL").assertIsDisplayed()
        rule.target("Visibility: Public").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(draft = true) }
        rule.target("Visibility: Draft").assertIsDisplayed()
        // No icon on Public, the crossed eye on Draft.
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Language to FieldError.Required)) }
        val chip = rule.target("Language")
        assertEquals("Your site needs this field.", chip.fetchSemanticsNode().config[SemanticsProperties.Error])
        val label = rule.onNode(hasText("Language") and hasAnyAncestor(hasContentDescription("Language")), useUnmergedTree = true)
        assertEquals(colors!!.error, label.textLayout().layoutInput.style.color)
        // Hidden chips: a folder without a language key, a site without drafts.
        rule.runOnIdle { state = base.copy(languageShown = false, visibilityShown = false) }
        rule.onAllNodes(hasContentDescription("Language", substring = true)).assertCountEquals(0)
        rule.onAllNodes(hasContentDescription("Visibility", substring = true)).assertCountEquals(0)
    }

    @Test fun fieldsHaveTheirLabels() {
        val text = field()
        setScreen(base.copy(fieldsOpen = true, autoTitle = FOG_TITLE), text)
        fun texts(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertTrue(texts("composer-title").toString(), "Title" in texts("composer-title"))
        assertTrue(texts("composer-description").toString(), "Description" in texts("composer-description"))
        assertEquals(listOf("Write your post"), texts("composer-text"))
        rule.runOnIdle { text.edit { append(FOG) } }
        // The text keeps its label when the placeholder is gone.
        assertEquals(listOf("Write your post"), texts("composer-text"))
        node("composer-text").assert(hasText(FOG))
    }

    @Test fun textUsesTheMarkdownStyleAndTheTextColour() {
        setScreen(writing, field(WRITING))
        val layout = node("composer-text").textLayout()
        val text = layout.layoutInput.text
        fun styleAt(sub: String): List<SpanStyle> {
            val at = text.text.indexOf(sub)
            return text.spanStyles.filter { it.start <= at && at < it.end }.map { it.item }
        }
        assertEquals(colors!!.onSurface, layout.layoutInput.style.color)
        assertTrue(styleAt("czereśnie").any { it.fontWeight == FontWeight.Bold })
        assertTrue(styleAt("#podroz").any { it.color == colors!!.primary })
        assertTrue(styleAt("**").any { it.color == colors!!.onSurfaceVariant })
        assertTrue(styleAt("Rozkład").any { it.fontWeight == FontWeight.Bold })
        assertTrue(styleAt("https://example.org").any { it.color == colors!!.onSurfaceVariant })
        assertTrue(styleAt("stronie przystani").none { it.color != Color.Unspecified })
    }

    @Test fun suggestionsAreChipsUnderTheirName() {
        setScreen(writing, field(WRITING))
        node("composer-suggestions").assert(hasContentDescription("Tags used before"))
        val chip = rule.onNode(hasText("#prom") and hasAnyAncestor(hasTestTag("composer-suggestions")), useUnmergedTree = true)
        assertEquals(colors!!.primary, chip.textLayout().layoutInput.style.color)
        rule.target("#przystan").performClick()
        assertEquals(listOf("tag:przystan"), calls)
        // The bottom row has no hairline of its own under the suggestions: its 4 dp padding follows them directly.
        assertEquals(bounds(node("composer-suggestions")).bottom + dp(4f), bounds(node("composer-bottom")).top, 1f)
    }

    @Test fun tapBelowTheTextPutsTheCursorAtTheEnd() {
        val text = TextFieldState(FOG, TextRange(0))
        setScreen(base.copy(autoTitle = FOG_TITLE), text)
        // A tap inside the text keeps its place.
        node("composer-text").performTouchInput { click(center) }
        rule.runOnIdle { assertTrue(text.selection.start < FOG.length) }
        val fields = bounds(node("composer-fields"))
        rule.onNodeWithTag("composer-fields").performTouchInput { click(androidx.compose.ui.geometry.Offset(width / 2f, fields.height - 20f)) }
        rule.runOnIdle { assertEquals(TextRange(FOG.length), text.selection) }
        assertEquals(true, node("composer-text").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused))
    }

    @Test fun sendShowsItsBusyStateWhileSending() {
        setScreen(base.copy(autoTitle = FOG_TITLE, busy = Busy.Sending), field(FOG))
        val send = rule.target("Send").assertIsEnabled()
        assertEquals("Sending", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.onNode(hasTestTag("composer-sending") and hasAnyAncestor(hasTestTag("composer-bottom")), useUnmergedTree = true).assertIsDisplayed()
        send.performClick()
        assertEquals(listOf("send"), calls)
    }

    @Test fun messagesAreSnackbarsAndSaveFailedOffersRetry() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE, message = ComposerMessage.CannotSendHere))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.onNodeWithText("This post cannot be sent to this folder. Check Where posts go in Settings.").assertIsDisplayed()
        rule.onAllNodes(hasText("Retry")).assertCountEquals(0)
        rule.mainClock.advanceTimeBy(5_000)
        rule.waitUntil(10_000) { "shown" in calls }
        for ((message, sentence) in listOf(
            ComposerMessage.NoFreeName to "Change the title to get another file name.",
            ComposerMessage.SendFailed to "Could not save the post. Try again.",
        )) {
            calls.clear()
            rule.runOnIdle { state = state.copy(message = null) }
            rule.runOnIdle { state = state.copy(message = message) }
            rule.onNodeWithText(sentence).assertIsDisplayed()
            rule.onAllNodes(hasText("Retry")).assertCountEquals(0)
            rule.mainClock.advanceTimeBy(5_000)
            rule.waitUntil(10_000) { "shown" in calls }
        }
        calls.clear()
        rule.runOnIdle { state = state.copy(message = ComposerMessage.SaveFailed) }
        rule.onNodeWithText("Could not save the post. Try again.").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(10_000)
        // Kept: it has no timeout and is not reported shown.
        rule.onNodeWithText("Could not save the post. Try again.").assertIsDisplayed()
        assertFalse("shown" in calls)
        rule.target("Retry").performClick()
        assertEquals(listOf("retry"), calls)
        // The retry runs; when it fails the state still holds SaveFailed and the snackbar comes back.
        rule.runOnIdle { state = state.copy(busy = Busy.Saving) }
        rule.onAllNodes(hasText("Retry")).assertCountEquals(0)
        rule.runOnIdle { state = state.copy(busy = null) }
        rule.target("Retry").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(message = null) }
        rule.onAllNodes(hasText("Could not save the post. Try again.")).assertCountEquals(0)
    }

    @Test fun authorDialogIsTheSharedOneKeyedByTheAsk() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE, author = AuthorAsk(1, saving = false, failed = false)))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.assertNamedDialog("Author")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        rule.onNode(hasText("Every post is saved under a name. Set yours once.") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.assertInsidePanel("Cancel")
        rule.assertInsidePanel("Save")
        rule.onNodeWithTag("author-name").performTextInput("Ola")
        rule.onNodeWithTag("author-email").performTextInput("ola@example.org")
        rule.onNode(hasText("Save") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf("author:Ola:ola@example.org"), calls)
        // A failed save keeps the typed values (the same ask); a new ask starts fresh.
        rule.runOnIdle { state = state.copy(author = AuthorAsk(1, saving = false, failed = true)) }
        rule.onNodeWithTag("author-name").assert(hasText("Ola"))
        rule.runOnIdle { state = state.copy(author = AuthorAsk(2, saving = false, failed = false)) }
        assertEquals("", rule.onNodeWithTag("author-name").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        rule.onNode(hasText("Cancel") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf("author:Ola:ola@example.org", "dismiss"), calls)
    }

    // ---- Large text (E.2, I) ----

    private fun assertNotCutAcross(where: String) {
        val texts = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(where)), useUnmergedTree = true)
        val window = bounds(rule.onRoot())
        for (i in texts.fetchSemanticsNodes().indices) {
            val n = texts[i]
            val layout = n.textLayout()
            val node = n.fetchSemanticsNode()
            val what = "$where: ${layout.layoutInput.text}"
            for (line in 0 until layout.lineCount) {
                assertFalse("$what ellipsized", layout.isLineEllipsized(line))
                assertTrue("$what: line $line runs past its box", layout.getLineRight(line) <= node.size.width + 0.5f)
            }
            assertFalse("$what is cut by its height", layout.didOverflowHeight)
            assertEquals("$what is laid out whole", layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            val shown = node.boundsInRoot
            assertEquals("$where: ${layout.layoutInput.text} is whole across", node.size.width.toFloat(), shown.width, 1f)
            assertTrue("$where: ${layout.layoutInput.text} inside the window", shown.left >= window.left - 0.5f && shown.right <= window.right + 0.5f)
        }
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun largePolishTextIsWholeAndSendStaysOnScreen() {
        RuntimeEnvironment.setFontScale(2f)
        setScreen(polish.copy(draft = true), field(FERRY))
        assertEquals(2, headerLines("Zamknij", "Język"))
        assertNotCutAcross("composer-header")
        assertNotCutAcross("composer-bottom")
        val send = bounds(rule.target("Wyślij jako szkic"))
        val window = bounds(rule.onRoot())
        assertTrue("$send inside $window", send.left >= window.left && send.right <= window.right && send.bottom <= window.bottom)
        // The title line keeps its label and preview on one line.
        val line = bounds(node("composer-title-line"))
        val label = bounds(rule.onNode(hasText("Tytuł") and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true))
        val preview = bounds(rule.onNode(hasText(FERRY_TITLE) and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true))
        assertTrue(label.top < preview.bottom && preview.top < label.bottom && label.bottom <= line.bottom)
        for (target in listOf("Zamknij", "Folder: wpisy", "Język: PL", "Widoczność: Szkic", "Wyślij jako szkic")) rule.target(target).assertTarget48()
    }

    @Test @Config(qualifiers = "pl-w360dp-h400dp-xhdpi")
    fun shortWindowStillShowsALineOfTextAboveTheBottomRow() {
        RuntimeEnvironment.setFontScale(2f)
        setScreen(polish.copy(draft = true), field("Prom spóźnił się dwie godziny."))
        val text = node("composer-text")
        // The field's node holds its 14 dp top padding; its first line must end above the bottom row.
        val firstLineBottom = bounds(text).top + dp(14f) + text.textLayout().getLineBottom(0)
        val bottomRow = bounds(node("composer-bottom"))
        assertTrue("the first line ends at $firstLineBottom, the bottom row starts at ${bottomRow.top}", firstLineBottom <= bottomRow.top)
        assertTrue(bounds(rule.target("Wyślij jako szkic")).bottom <= bounds(rule.onRoot()).bottom)
    }

    // ---- The freeze: the view model's gate and read-only fields (notes for Task 10c) ----

    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val io = Executors.newSingleThreadExecutor()
    private val fake = HeldOutbox()
    private var siteGate: CountDownLatch? = null

    @After fun tearDown() {
        fake.hold?.countDown()
        siteGate?.countDown()
        owner.viewModelStore.clear()
        io.shutdown()
    }

    private fun model(): ComposerViewModel = ViewModelProvider(owner, viewModelFactory {
        initializer {
            ComposerViewModel(
                outbox = fake,
                site = {
                    siteGate?.await(30, TimeUnit.SECONDS)
                    Site("git@git.example.org:ola/blog.git", "main", workedExample)
                },
                saveAuthor = { true },
                cure = {},
                usedTags = { emptyList() },
                defaultLanguage = null,
                id = null,
                io = io.asCoroutineDispatcher(),
            )
        }
    })[ComposerViewModel::class.java]

    private fun setModel(vm: ComposerViewModel) = rule.setContent {
        WpisnikTheme(dark = false, dynamicColor = false) {
            val state by vm.state.collectAsState()
            view = LocalView.current
            ComposerScreen(
                state, vm.text, vm.title, vm.description, vm.gate,
                onClose = vm::close, onFolder = vm::chooseFolder, onLanguage = vm::chooseLanguage, onDraft = vm::chooseDraft,
                onToggleFields = vm::toggleFields, onSuggestion = vm::takeSuggestion, onSend = vm::send,
                onAuthorSave = vm::saveAuthorAndSend, onAuthorDismiss = vm::dismissAuthor, onMessageShown = vm::messageShown,
                onRetrySave = vm::retrySave,
            )
        }
    }

    private fun key(code: Int, meta: Int = 0) = rule.runOnIdle {
        val t = android.os.SystemClock.uptimeMillis()
        view.dispatchKeyEvent(HardwareKey(t, KeyEvent.ACTION_DOWN, code, meta))
        view.dispatchKeyEvent(HardwareKey(t, KeyEvent.ACTION_UP, code, meta))
    }

    private fun focus(tag: String) {
        rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus)
        rule.waitForIdle()
    }

    /** Hardware typing, Ctrl+Z and Ctrl+Shift+Z into [tags] change nothing; a stale input connection commits nothing. */
    private fun assertRefused(vm: ComposerViewModel, tags: List<String>) {
        val fields = mapOf("composer-text" to vm.text, "composer-title" to vm.title, "composer-description" to vm.description)
        for (tag in tags) {
            val state = fields.getValue(tag)
            val before = state.text.toString()
            focus(tag)
            rule.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
            key(KeyEvent.KEYCODE_X)
            key(KeyEvent.KEYCODE_Z, CTRL)
            key(KeyEvent.KEYCODE_Z, CTRL or SHIFT)
            view.onCreateInputConnection(EditorInfo())?.let { input -> rule.runOnIdle { input.commitText("y", 1) } }
            rule.runOnIdle { assertEquals("$tag while frozen", before, state.text.toString()) }
        }
    }

    /** Loaded, the three fields typed into by hardware keys (which works), and Undo then Redo shown to work too. */
    private fun typedModel(): ComposerViewModel {
        val vm = model()
        setModel(vm)
        await("loaded") { vm.state.value.loaded }
        rule.runOnIdle { vm.toggleFields() }
        for ((tag, state) in listOf("composer-title" to vm.title, "composer-description" to vm.description, "composer-text" to vm.text)) {
            focus(tag)
            key(KeyEvent.KEYCODE_F)
            key(KeyEvent.KEYCODE_O)
            rule.runOnIdle { assertTrue("$tag takes typing", state.text.endsWith("fo")) }
        }
        key(KeyEvent.KEYCODE_Z, CTRL)
        rule.runOnIdle { assertTrue("Undo works while editable", vm.text.text.toString() != "fo") }
        key(KeyEvent.KEYCODE_Z, CTRL or SHIFT)
        rule.runOnIdle { assertEquals("Redo works while editable", "fo", vm.text.text.toString()) }
        return vm
    }

    /** The gate alone: an input connection commit in the same main-thread turn that freezes the editor gets nothing in. */
    private fun assertGateRefusesInTheSameTurn(vm: ComposerViewModel, freeze: () -> Unit) {
        focus("composer-text")
        val input = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        val before = vm.text.text.toString()
        rule.runOnUiThread {
            freeze()
            input.commitText("y", 1)
            assertEquals("the gate", before, vm.text.text.toString())
        }
    }

    /**
     * Waits up to 10 s of real time for work on the io thread. The rule's own wait counts the test clock, which a
     * focused field's cursor animation moves on by a frame per round, faster than a real thread finishes.
     */
    private fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            rule.waitForIdle()
            if (condition()) return
            check(System.nanoTime() < end) { "$what: not within 10 s" }
            Thread.sleep(10)
        }
    }

    private fun idle(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.waitForIdle()
    }

    @Test fun frozenBeforeLoadRefusesTypingUndoAndRedo() {
        siteGate = CountDownLatch(1)
        val vm = model()
        setModel(vm)
        rule.runOnIdle { vm.toggleFields() }
        assertFalse(vm.state.value.loaded)
        assertRefused(vm, listOf("composer-text", "composer-title"))
        siteGate!!.countDown()
        await("loaded") { vm.state.value.loaded }
        focus("composer-text")
        key(KeyEvent.KEYCODE_F)
        rule.runOnIdle { assertEquals("f", vm.text.text.toString()) }
    }

    @Test fun frozenWhileClosingRefusesTypingUndoAndRedo() {
        val vm = typedModel()
        await("idle") { vm.state.value.busy == null }
        fake.hold = CountDownLatch(1)
        assertGateRefusesInTheSameTurn(vm) { vm.close() }
        assertEquals(Busy.Closing, vm.state.value.busy)
        assertRefused(vm, listOf("composer-text", "composer-title", "composer-description"))
    }

    @Test fun frozenWhileSendingRefusesTypingUndoAndRedo() {
        val vm = typedModel()
        idle(400)
        await("can send") { vm.state.value.canSend }
        fake.hold = CountDownLatch(1)
        assertGateRefusesInTheSameTurn(vm) { vm.send() }
        assertEquals(Busy.Sending, vm.state.value.busy)
        assertRefused(vm, listOf("composer-text", "composer-title", "composer-description"))
    }

    @Test fun frozenWhileSavingRefusesTypingUndoAndRedo() {
        fake.saveFails = true
        val vm = typedModel()
        await("SaveFailed") { vm.state.value.message == ComposerMessage.SaveFailed }
        fake.saveFails = false
        fake.hold = CountDownLatch(1)
        assertGateRefusesInTheSameTurn(vm) { vm.retrySave() }
        assertEquals(Busy.Saving, vm.state.value.busy)
        assertRefused(vm, listOf("composer-text", "composer-title", "composer-description"))
    }

    @Test fun frozenUnderTheAuthorDialogRefusesTypingUndoAndRedo() {
        fake.answer = SendOutcome.NoAuthor
        val vm = typedModel()
        idle(400)
        await("can send") { vm.state.value.canSend }
        rule.runOnIdle { vm.send() }
        await("the author dialog") { vm.state.value.author != null }
        rule.assertNamedDialog("Author")
        assertRefused(vm, listOf("composer-text", "composer-title", "composer-description"))
    }
}
