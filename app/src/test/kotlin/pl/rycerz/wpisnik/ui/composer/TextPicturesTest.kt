package pl.rycerz.wpisnik.ui.composer

import android.os.Looper
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PictureSpot
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostPictures
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.SendOutcome
import pl.rycerz.wpisnik.photos.PhotoBatch
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.workedExample
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

private const val TEXT = "Mountains all day.\n\nThen the ferry.\n\n#norway"

/** The editor, its view model and the drawn pictures together: what a finger does and what the post then says. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class TextPicturesTest {
    @get:Rule val rule = createComposeRule()

    private val pass = photo('1', "The pass")
    private val ferry = photo('2')
    private val lake = photo('3', "Lake")
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val outbox = object : ComposerOutbox {
        override fun saveDraft(id: String?, draft: PostDraft) = "draft"
        override fun send(id: String, draft: PostDraft, dueAt: OffsetDateTime?): SendOutcome = SendOutcome.NoAuthor
        override fun discard(id: String) = true
        override fun draft(id: String): PostDraft? = null
    }
    private val vm by lazy {
        ViewModelProvider(owner, viewModelFactory {
            initializer {
                ComposerViewModel(outbox, {
                    Site("git@git.example.org:ola/blog.git", "main",
                        workedExample.copy(media = MediaRule("public/media", "/media", "sha256-sharded")))
                }, { CompletableDeferred(true) }, {}, { emptyList() }, null, null, Dispatchers.Main.immediate)
            }
        })[ComposerViewModel::class.java]
    }

    @After fun leave() = owner.viewModelStore.clear()

    private fun photo(digit: Char, description: String = "") = DraftPhoto(digit.toString().repeat(64), "webp", description)
    private fun address(photo: DraftPhoto) = photo.sha256.let { "/media/${it.take(2)}/${it.take(2)}/${it.take(2)}/$it.webp" }
    private fun line(photo: DraftPhoto, description: String = photo.description) = "![$description](${address(photo)})"

    @OptIn(ExperimentalMaterial3Api::class)
    private fun open(text: String, vararg photos: DraftPhoto) {
        rule.setContent {
            // Android moves a touch ripple in real time, so a picture would catch it anywhere.
            WpisnikTheme(dark = false, dynamicColor = false) { CompositionLocalProvider(LocalRippleConfiguration provides null) {
                val state by vm.state.collectAsState()
                ComposerScreen(
                    state, vm.text, vm.title, vm.description, vm.gate, vm::frozenNow, onClose = {}, onFolder = {},
                    onLanguage = {}, onDraft = {}, onToggleFields = {}, onSuggestion = {}, onSend = {},
                    onAuthorSave = { _, _ -> }, onAuthorDismiss = {}, onMessageShown = {}, onRetrySave = {},
                    photoActions = PhotoActions(choose = vm::preparePicker, describe = vm::describePhoto, place = vm::placePhoto,
                        remove = vm::removePhoto, returnPhoto = vm::returnPhoto, drop = vm::dropPicture,
                        describeInText = vm::describeInText, removeInText = vm::removeInText, step = vm::stepPicture,
                        toEnd = vm::toEnd, undo = vm::undoRemoval, forget = {}),
                    preview = { photo, modifier -> TestPhoto(photo, modifier) },
                    bodyGate = vm.bodyGate,
                )
            } }
        }
        rule.runOnIdle {
            vm.text.edit { append(text) }
            vm.importPhotos { PhotoBatch(photos.toList()) }
        }
        rule.waitForIdle()
    }

    private fun drop(source: PictureSource, spot: PictureSpot?) {
        rule.runOnIdle { vm.dropPicture(source, spot) }
        rule.waitForIdle()
    }

    /** The first of [indices] above the paragraph with [words], the others beside it. */
    private fun grid(words: String, vararg indices: Int) {
        drop(PictureSource.New(indices[0]), PictureSpot.Gap(vm.text.text.indexOf(words)))
        for (index in indices.drop(1)) drop(PictureSource.New(index), PictureSpot.Beside(lines().last { it.end < vm.text.text.indexOf(words) }.start, after = true))
    }

    private fun lines() = PostPictures.groups(vm.text.text.toString()).flatMap { it.lines }

    private fun assertText(expected: String) = rule.runOnIdle { assertEquals(expected, vm.text.text.toString()) }
    private fun strip() = rule.runOnIdle { vm.state.value.photos.filter { it.placement == null }.map { it.sha256.first() }.joinToString("") }

    /** From the middle of [tag], held, to [to] on the screen. */
    private fun drag(tag: String, to: Offset, drop: Boolean = true) {
        val from = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.center
        rule.onNode(isRoot()).performTouchInput {
            down(from)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(from + Offset(0f, 2f))
            moveTo(to)
            if (drop) up()
        }
        rule.waitForIdle()
    }

    /** The middle of the words, on the screen. */
    private fun at(words: String): Offset {
        val field = rule.onNodeWithTag("composer-text").fetchSemanticsNode()
        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        rule.runOnIdle { field.config.getOrNull(SemanticsActions.GetTextLayoutResult)!!.action!!(results) }
        val box = results.single().getBoundingBox(vm.text.text.indexOf(words))
        val inset = with(rule.density) { Offset(16f * density, 14f * density) }
        return field.boundsInRoot.topLeft + inset + box.center
    }

    /** The live check colours Send. It runs shortly after the last change. */
    private fun picture(name: String) {
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        rule.waitUntil(5_000) { vm.state.value.canSend }
        rule.captureWindows(name)
    }

    private fun select(range: TextRange) {
        rule.onNodeWithTag("composer-text").performTextInputSelection(range)
        rule.waitForIdle()
    }

    private fun press(key: Key) {
        rule.onNodeWithTag("composer-text").performKeyInput { pressKey(key) }
        rule.waitForIdle()
    }

    @Test fun drawsGridsInTheirPlacesAndTheRestAtTheEnd() {
        open(TEXT, pass, ferry, lake, photo('4'), photo('5', "Snow"), photo('6'))
        grid("Then", 0, 1)
        grid("#norway", 2, 3, 4)
        picture("composer-text-pictures")
    }

    @Test @Config(qualifiers = "pl-w320dp-h640dp-xhdpi", fontScale = 2f)
    fun drawsGridsWithLargeTextInPolish() {
        open("Góry.\n\nProm.", pass, ferry, lake)
        grid("Prom", 0, 1, 2)
        picture("composer-text-pictures-pl-large")
    }

    @Test fun aPictureGoesFromTheStripIntoTheTextIntoAGridAndBack() {
        open(TEXT, pass, ferry, lake)
        drag("photo-edit-0", at("Then") - Offset(0f, 20f))
        assertText("Mountains all day.\n\n${line(pass)}\n\nThen the ferry.\n\n#norway")
        assertEquals("23", strip())
        // The right half of the picture is the place after it.
        val first = rule.onNodeWithTag("text-photo-edit-0").fetchSemanticsNode().boundsInRoot
        drag("photo-edit-1", first.center + Offset(100f, 0f), drop = false)
        picture("composer-picture-held")
        rule.onNode(isRoot()).performTouchInput { up() }
        assertText("Mountains all day.\n\n${line(pass)}\n${line(ferry)}\n\nThen the ferry.\n\n#norway")
        drag("text-photo-edit-0", at("Mountains") - Offset(0f, 30f))
        assertText("${line(pass)}\n\nMountains all day.\n\n${line(ferry)}\n\nThen the ferry.\n\n#norway")
        drag("text-photo-edit-1", rule.onNodeWithTag("photos-at-end").fetchSemanticsNode().boundsInRoot.center)
        assertText("${line(pass)}\n\nMountains all day.\n\nThen the ferry.\n\n#norway")
        assertEquals("32", strip())
        // Let go of over itself, nothing moves and nothing opens.
        drag("text-photo-edit-0", rule.onNodeWithTag("text-photo-edit-0").fetchSemanticsNode().boundsInRoot.center)
        assertText("${line(pass)}\n\nMountains all day.\n\nThen the ferry.\n\n#norway")
        rule.onNodeWithTag("photo-description").assertDoesNotExist()
    }

    @Test fun anEmptyStripStillTakesAPictureBack() {
        open("One.\n\nTwo.", pass)
        grid("Two", 0)
        drag("text-photo-edit-0", at("Two"), drop = false)
        val end = rule.onNodeWithTag("photos-at-end").fetchSemanticsNode().boundsInRoot.center
        rule.onNode(isRoot()).performTouchInput { moveTo(end); up() }
        assertText("One.\n\nTwo.")
        assertEquals("1", strip())
    }

    @Test fun theSheetDescribesAndMovesWithoutADrag() {
        open("One.\n\nTwo.", pass, ferry)
        grid("Two", 0)
        rule.onNodeWithTag("text-photo-edit-0").performClick()
        rule.onNodeWithTag("photo-description").performTextReplacement("The *high* [pass]")
        picture("composer-text-picture-sheet")
        rule.onNodeWithText("Move up").performClick()
        val described = "![The \\*high\\* \\[pass\\]](${address(pass)})"
        assertText("$described\n\nOne.\n\nTwo.")
        rule.onNodeWithText("Move up").assertIsNotEnabled()
        repeat(2) { rule.onNodeWithText("Move down").performClick() }
        assertText("One.\n\nTwo.\n\n$described\n\n")
        // Below the last place in the text is the strip, where the sheet has nothing left to show.
        rule.onNodeWithText("Move down").performClick()
        assertText("One.\n\nTwo.")
        rule.onNodeWithTag("photo-description").assertDoesNotExist()
        rule.runOnIdle { assertEquals(listOf("", "The *high* [pass]"), vm.state.value.photos.map { it.description }) }
        drop(PictureSource.New(1), PictureSpot.Gap(0))
        rule.onNodeWithTag("text-photo-edit-0").assertExists()
        rule.onNodeWithTag("photo-description").assertDoesNotExist()
    }

    @Test fun theSheetClosesWithThePictureItSentToTheEnd() {
        open("One.\n\nTwo.", pass, lake)
        grid("Two", 0, 1)
        rule.onNodeWithTag("text-photo-edit-0").performClick()
        rule.onNodeWithText("To the end").performClick()
        rule.onNodeWithTag("photo-description").assertDoesNotExist()
        assertText("One.\n\n${line(lake)}\n\nTwo.")
        assertEquals("1", strip())
    }

    @Test fun aScreenReaderMovesAPictureByActions() {
        open("One.\n\nTwo.", pass)
        grid("Two", 0)
        val actions = rule.onNodeWithTag("text-photo-edit-0").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move up", "Move down", "To the end"), actions.map { it.label })
        rule.runOnIdle { actions[0].action() }
        assertText("${line(pass)}\n\nOne.\n\nTwo.")
    }

    @Test fun typingNeverReachesTheLinesBehindAPicture() {
        open("One.\n\nTwo.", pass, ferry)
        grid("Two", 0, 1)
        val grid = "${line(pass)}\n${line(ferry)}"
        val text = "One.\n\n$grid\n\nTwo."
        val start = 6
        val end = start + grid.length
        assertText(text)
        // The cursor steps over the pictures both ways, and a selection takes them whole.
        for ((from, to, at) in listOf(Triple(4, 5, end + 1), Triple(end + 1, end, 4), Triple(end + 2, end + 1, end + 1), Triple(0, end - 9, end + 1))) {
            select(TextRange(from))
            select(TextRange(to))
            rule.runOnIdle { assertEquals("$from to $to", TextRange(at), vm.text.selection) }
        }
        // A finger wanders inside the pictures, then a key takes one step back off their edge.
        for ((reached, whole) in listOf(2 to 2, start + 20 to end, start + 90 to end, start + 5 to end, end - 1 to start)) {
            select(TextRange(2, reached))
            rule.runOnIdle { assertEquals("to $reached", TextRange(2, whole), vm.text.selection) }
        }

        case(text, TextRange(end + 1), "One.\n\n$grid\n\nx\n\nTwo.", end + 3, type)
        case(text, TextRange(end + 2), "One.\n\n$grid\n\nxTwo.", end + 3, type)
        case(text, TextRange(4), "One.x\n\n$grid\n\nTwo.", 5, type)
        case(text, TextRange(4), "One.\n\n$grid\n\nTwo.", 4) { press(Key.Delete) }
        case(text, TextRange(end + 1), text, end + 1) { press(Key.Delete) }
        case(text, TextRange(end + 1, end + 4), "One.\n\n$grid\n\nxo.", end + 3, type)
        case(text, TextRange(2, end + 2), "OnxTwo.", 3, type)
        case("One.\n\n$grid", TextRange(end), "One.\n\n$grid\n\n ", end + 3) { write(" ") }
        // Nothing separates the picture from what is above it: an opened post's first line, a heading, spaces.
        case("\n$grid\n\nTwo.", TextRange(0), "x\n\n$grid\n\nTwo.", 1, type)
        case("# One\n$grid\n\nTwo.", TextRange(1), " One\n\n$grid\n\nTwo.", 0) { press(Key.Backspace) }
        case("# One\n$grid\n\nTwo.", TextRange(5), "# One\n\n\n$grid\n\nTwo.", 6) { write("\n") }
        case("One.\n \n$grid\n\nTwo.", TextRange(6), "One.\n x\n\n$grid\n\nTwo.", 7, type)
        // Only spaces above a first picture, and the last empty line given up.
        case(" \n$grid\n\nTwo.", TextRange(1), " \n$grid\n\nTwo.", 1) { press(Key.Delete) }
        case("One.\n\n\n$grid\n\nTwo.", TextRange(5), "One.\n\n$grid\n\nTwo.", 4) { press(Key.Delete) }
        // A heading deleted right above leaves its line to write on.
        case("One.\n\n# H\n$grid\n\nTwo.", TextRange(6, 9), "One.\n\nx\n\n$grid\n\nTwo.", 7) { press(Key.Delete); type() }
        // Also when its line break goes with it, wherever the heading stood.
        for (above in listOf("One.\n\n", "One.\n", "", "${line(pass)}\n\n")) {
            case("$above# H\n$grid\n\nTwo.", TextRange(above.length, above.length + 4), "${above}x\n\n$grid\n\nTwo.", above.length + 1) {
                press(Key.Delete)
                type()
            }
        }
        case("One.\n\n\n\n$grid\n\nTwo.", TextRange(6, 8), "One.\n\n\n$grid\n\nTwo.", 5) { press(Key.Delete) }
        // An empty line that starts the text can go for good.
        case("\n$grid\n\nTwo.", TextRange(0), "$grid\n\nTwo.", grid.length + 1) { press(Key.Delete) }
        // Two edits away, a heading right below a picture stays where the writer put it.
        case("$grid\n# Two\n\nThree.", TextRange(grid.length + 14), "$grid\n# Two\n\nThree.x", grid.length + 15, type)
    }

    private val type = { write("x") }

    private fun write(words: String) {
        rule.onNodeWithTag("composer-text").performTextInput(words)
        rule.waitForIdle()
    }

    private fun case(text: String, selection: TextRange, expected: String, cursor: Int, act: () -> Unit) {
        rule.runOnIdle { vm.text.edit { replace(0, length, text); this.selection = TextRange(0) } }
        select(selection)
        act()
        assertText(expected)
        rule.runOnIdle { assertEquals(expected, TextRange(cursor), vm.text.selection) }
    }

    @Test fun theCursorFindsALineAboveTheFirstPictureAndBetweenTwoGrids() {
        open("One.", pass, ferry)
        grid("One", 0)
        drop(PictureSource.New(1), PictureSpot.Gap(lines().single().start))
        val (first, second) = line(ferry) to line(pass)
        assertText("$first\n\n$second\n\nOne.")
        val tiles = listOf(0, 1).map { rule.onNodeWithTag("text-photo-edit-$it").fetchSemanticsNode().boundsInRoot }
        assertEquals("two grids are not one", 48f, tiles[1].top - tiles[0].bottom, 2f)
        case("$first\n\n$second\n\nOne.", TextRange(first.length + 1), "$first\n\nx\n\n$second\n\nOne.", first.length + 3, type)
        case("$first\n\n\n$second\n\nOne.", TextRange(first.length + 1), "$first\n\n\n$second\n\nOne.", first.length + 1) { press(Key.Delete) }
        rule.runOnIdle { vm.text.edit { replace(0, length, "$first\n\nOne."); selection = TextRange(length) } }
        select(TextRange(first.length + 1))
        rule.onNodeWithTag("composer-text").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.DirectionUp) } }
        rule.runOnIdle { assertEquals(TextRange(first.length + 1, 0), vm.text.selection) }
        select(TextRange(first.length + 1))
        press(Key.DirectionUp)
        write("x")
        assertText("x\n\n$first\n\nOne.")
    }

    @Test fun aSelectionGoesUpPastPictures() {
        open("One.\n\nTwo.", pass, ferry)
        grid("Two", 0, 1)
        val grid = "${line(pass)}\n${line(ferry)}"
        fun up(): Int {
            rule.onNodeWithTag("composer-text").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.DirectionUp) } }
            return rule.runOnIdle { vm.text.selection.end }
        }
        fun show(text: String, selection: TextRange) {
            rule.runOnIdle { vm.text.edit { replace(0, length, text); this.selection = TextRange(0) } }
            select(selection)
        }
        // The picture first, then the end of the line above it, and on to the start of the text.
        for ((above, gap) in listOf("One.\n\nMore.\n\n" to 2, "One.\n\n# More\n" to 1, "One.\n\n${line(pass)}\n\n" to 2, "\n" to 1, "" to 0)) {
            for (below in listOf("\n\nTwo.", "")) {
                val text = "$above$grid$below"
                show(text, TextRange(minOf(above.length + grid.length + 1, text.length)))
                val ends = List(9) { up() }
                assertEquals(text, listOf(above.length, above.length - gap), ends.take(2))
                assertEquals(text, 0, ends.last())
                assertText(text)
            }
        }
        // The same way back for a selection that began above.
        show("One.\n\n$grid\n\nTwo.", TextRange(1, 6 + grid.length + 1))
        assertEquals(listOf(6, 4), List(2) { up() })
        rule.runOnIdle { assertEquals(1, vm.text.selection.start) }
        // Shrunk to nothing it is a cursor on its way up: it gets a line above a first picture, never one between two.
        val pair = "${line(pass)}\n\n${line(ferry)}"
        show("$pair\n\nTwo.", TextRange(0, pair.length + 6))
        repeat(9) { up() }
        assertText("\n$pair\n\nTwo.")
        rule.runOnIdle { assertEquals(TextRange(0), vm.text.selection) }
        show("One.\n\n$pair\n\nTwo.", TextRange(6 + line(pass).length, 6 + pair.length + 1))
        repeat(2) { up() }
        assertText("One.\n\n$pair\n\nTwo.")
        // Down and Left leave the selection on their own side of the picture.
        show("$grid\n\nTwo.", TextRange(grid.length + 1))
        up()
        press(Key.DirectionDown)
        assertText("$grid\n\nTwo.")
        rule.runOnIdle { assertEquals(TextRange(grid.length + 1), vm.text.selection) }
        show("One.\n\n$pair\n\nTwo.", TextRange(6 + pair.length + 1))
        repeat(2) { up() }
        press(Key.DirectionLeft)
        rule.runOnIdle { assertTrue("${vm.text.selection}", vm.text.selection.end < 6 + pair.length) }
        // A deleted selection leaves the cursor where it was: below the upper picture.
        val upper = "One.\n\n${line(pass)}"
        show("One.\n\n$pair\n\nTwo.", TextRange(6 + pair.length + 1))
        repeat(2) { up() }
        press(Key.Delete)
        assertText("$upper\n\nTwo.")
        rule.runOnIdle { assertEquals(TextRange(upper.length + 1), vm.text.selection) }
        // Up goes up also from a selection that reached into the hidden lines above a grid.
        show("One.\n\n$grid\n\nTwo.", TextRange(4, 5))
        press(Key.DirectionUp)
        rule.runOnIdle { assertTrue("${vm.text.selection}", vm.text.selection.end <= 4) }
        // Down takes a grid of three as a whole too.
        val three = "$grid\n${line(pass)}"
        show("# One\n$three\n\nTwo.", TextRange(6 + three.length + 1))
        up()
        rule.onNodeWithTag("composer-text").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.DirectionDown) } }
        rule.runOnIdle { assertEquals(TextRange(6 + three.length + 1), vm.text.selection) }
        // Up from a selected picture stops between it and its neighbour, as it does without a selection.
        show("One.\n\n$pair\n\nTwo.", TextRange(6 + pair.length + 1))
        up()
        press(Key.DirectionUp)
        assertText("$upper\n\n\n${line(ferry)}\n\nTwo.")
        rule.runOnIdle { assertEquals(TextRange(upper.length + 1), vm.text.selection) }
    }

    @Test fun aFormatNeverTurnsAPictureIntoText() {
        open("One.\n\nTwo.", pass)
        grid("Two", 0)
        rule.runOnIdle { vm.toggleFormatting() }
        val picture = line(pass)
        fun format(kind: Format, text: String, range: TextRange, expected: String) {
            rule.runOnIdle {
                vm.text.edit { replace(0, length, text); selection = range }
                vm.format(kind, FormatTarget(vm.text))
                assertEquals(expected, vm.text.text.toString())
            }
        }
        val text = "One.\n\n$picture\n\nTwo."
        format(Format.Italic, text, TextRange(text.length - 5), "One.\n\n$picture\n\n**\n\nTwo.")
        format(Format.Heading, text, TextRange(6, 6 + picture.length), text)
        format(Format.Heading, text, TextRange(0, text.length), text)
        assertEquals(ComposerMessage.CannotFormat, vm.state.value.message)
        format(Format.Heading, "## One\n$picture\n\nTwo.", TextRange(4), "One\n\n$picture\n\nTwo.")
    }

    @Test fun movingPassesAPictureTheEditorCannotShow() {
        val foreign = "![x](https://other.invalid/x.jpg)"
        open("One.\n\n$foreign\n\nTwo.", pass)
        grid("![x]", 0)
        rule.runOnIdle { vm.stepPicture(lines().first(), null, down = true) }
        assertText("One.\n\n$foreign\n\n${line(pass)}\n\nTwo.")
    }

    @Test fun theKeyboardsUndoNeverBringsBackALineWithoutItsPhoto() {
        open("One.\n\nTwo.", pass)
        grid("Two", 0)
        val own = lines().single()
        select(TextRange(own.start, own.end))
        press(Key.Backspace)
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        rule.runOnIdle { vm.removePhoto(0) }
        rule.runOnIdle {
            assertTrue(vm.state.value.photos.isEmpty())
            assertFalse(vm.text.undoState.canUndo)
        }
    }

    @Test fun backspaceBelowAPictureRemovesItAndUndoBringsItBack() {
        open("One.\n\nTwo.", pass, ferry)
        grid("Two", 0, 1)
        val text = "One.\n\n${line(pass)}\n${line(ferry)}\n\nTwo."
        // Also when more empty lines follow.
        rule.runOnIdle { vm.text.edit { replace(text.indexOf("Two"), text.indexOf("Two"), "\n") } }
        select(TextRange(text.indexOf("Two") - 1))
        press(Key.Backspace)
        assertText("One.\n\n${line(pass)}\n\n\nTwo.")
        rule.onNodeWithText("Undo").performClick()
        rule.runOnIdle { vm.text.edit { replace(text.indexOf("Two"), text.indexOf("Two") + 1, "") } }
        select(TextRange(text.indexOf("Two")))
        press(Key.Backspace)
        assertText("One.\n\n${line(pass)}\n\nTwo.")
        rule.runOnIdle { assertEquals(listOf(pass.sha256), vm.state.value.photos.map { it.sha256 }) }
        assertFalse("Undo of the keyboard has nothing to restore", vm.text.undoState.canUndo)
        rule.onNodeWithText("Undo").performClick()
        assertText(text)
        rule.runOnIdle { assertEquals(2, vm.state.value.photos.size) }
        // The text moved on: the picture comes back to the strip, with the description it had in the text.
        rule.onNodeWithTag("text-photo-remove-0").performClick()
        rule.runOnIdle { vm.text.edit { append(" Later.") } }
        rule.onNodeWithText("Undo").performClick()
        assertText("One.\n\n${line(ferry)}\n\nTwo. Later.")
        assertEquals("1", strip())
        rule.runOnIdle { assertEquals("The pass", vm.state.value.photos.first { it.sha256 == pass.sha256 }.description) }
    }

    @Test fun aPhotoAddedTwiceLeavesTheTextOneCopyAtATime() {
        open("One.\n\nTwo.", pass, pass.copy(description = "Again"))
        grid("Two", 0, 1)
        rule.onNodeWithTag("text-photo-edit-1").performClick()
        rule.onNodeWithTag("photo-description").assertTextContains("Again")
        // Its sheet stays with it on the way past the other copy.
        rule.onNodeWithText("Move up").performClick()
        rule.onNodeWithTag("photo-description").assertTextContains("Again")
        rule.onNodeWithText("Done").performClick()
        rule.runOnIdle { assertEquals(listOf("Again", "The pass"), lines().map { it.description }) }
        drop(PictureSource.InText(lines().last()), null)
        assertText("One.\n\n${line(pass, "Again")}\n\nTwo.")
        assertEquals("1", strip())
        rule.onNodeWithTag("text-photo-remove-0").performClick()
        assertText("One.\n\nTwo.")
        rule.runOnIdle { assertEquals(1, vm.state.value.photos.size) }
    }

    @Test fun oneUndoBringsBackAllThatAHeldBackspaceTook() {
        open("One.\n\nTwo.", pass, ferry, lake)
        grid("Two", 0, 1, 2)
        val text = vm.text.text.toString()
        select(TextRange(text.indexOf("Two")))
        repeat(3) { press(Key.Backspace) }
        assertText("One.\n\nTwo.")
        rule.onNodeWithText("Undo").performClick()
        assertText(text)
        rule.runOnIdle { assertEquals(listOf(pass, ferry, lake).map { it.sha256 }, vm.state.value.photos.map { it.sha256 }) }
    }

    @Test fun photosChosenAtTheCursorLandThereAsOneGrid() {
        open("One.\n\nTwo.")
        select(TextRange(4))
        rule.onNodeWithTag("composer-add-photo").performClick()
        rule.onNodeWithText("At the cursor").performClick()
        picture("composer-photo-sources-cursor")
        rule.onNodeWithText("Choose photos").performClick()
        val request = rule.runOnIdle { vm.state.value.picker!! }
        assertEquals(4, request.cursor)
        rule.runOnIdle {
            vm.pickerLaunched()
            vm.importPhotos(selected = 3, cursor = request.cursor) {
                PhotoBatch(listOf(pass, ferry), mapOf(2 to pl.rycerz.wpisnik.photos.PhotoFailure.Read))
            }
        }
        rule.waitForIdle()
        assertText("One.\n\n${line(pass)}\n${line(ferry)}\n\nTwo.")
        assertTrue(vm.state.value.photoIssue is PhotoIssue.Skipped)
        // Nothing follows the cursor at the end, so there is nothing to ask.
        select(TextRange(vm.text.text.length))
        rule.onNodeWithTag("composer-add-photo").performClick()
        rule.onNodeWithText("At the cursor").assertDoesNotExist()
    }
}
