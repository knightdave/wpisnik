package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.ui.theme.AppBarHeight
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class PartsTest {
    @get:Rule val rule = createComposeRule()

    private fun set(content: @Composable () -> Unit) = rule.setContent { WpisnikTheme(dark = false, dynamicColor = false, content = content) }

    @Test fun chipTextNeverOverflows() {
        RuntimeEnvironment.setFontScale(2f)
        val chips: List<Triple<ChipKind, String, ImageVector?>> = listOf(
            Triple(ChipKind.Outline, "Not downloaded", WpisnikIcons.CloudOff),
            Triple(ChipKind.Waiting, "Waiting for connection", WpisnikIcons.CloudOff),
            Triple(ChipKind.Sending, "Sending", null),
            Triple(ChipKind.Failed, "The server refused the post", WpisnikIcons.Problem),
        )
        set {
            Column(Modifier.width(120.dp).testTag("column")) {
                chips.forEachIndexed { i, (kind, label, icon) -> StateChip(kind, label, icon, Modifier.testTag("chip-$i")) }
            }
        }
        val column = rule.onNodeWithTag("column").fetchSemanticsNode().boundsInRoot
        chips.forEachIndexed { i, (_, label, _) ->
            val chip = rule.onNodeWithTag("chip-$i").fetchSemanticsNode().boundsInRoot
            val node = rule.onNode(hasText(label), useUnmergedTree = true)
            val text = node.fetchSemanticsNode().boundsInRoot
            val layout = node.textLayout()
            assertFalse("$label overflows", layout.hasVisualOverflow)
            for (line in 0 until layout.lineCount) {
                assertTrue("$label line $line is wider than its box", layout.getLineRight(line) <= layout.size.width + 0.5f)
            }
            assertInside("$label chip in its column", chip, column)
            assertInside("$label in its chip", text, chip)
        }
    }

    @Test fun actionLineWithAndWithoutIcon() {
        val inline = 328.dp
        val wrapped = 120.dp
        val cases = listOf(inline to false, inline to true, wrapped to false, wrapped to true)
        set {
            Column {
                for ((width, withIcon) in cases) {
                    val id = "${width.value.toInt()}-$withIcon"
                    Box(Modifier.width(width).testTag("line-$id")) {
                        ActionLine(
                            icon = if (withIcon) {
                                { Box(Modifier.size(20.dp).testTag("icon-$id")) }
                            } else null,
                            message = { Text("Sign-in refused", Modifier.testTag("message-$id"), style = MaterialTheme.typography.bodyMedium) },
                            action = { TextButton(onClick = {}, modifier = Modifier.testTag("action-$id")) { Text("Retry") } },
                        )
                    }
                }
            }
        }
        val gap = with(rule.density) { 8.dp.toPx() }
        for ((width, withIcon) in cases) {
            val id = "${width.value.toInt()}-$withIcon"
            val line = bounds("line-$id")
            val message = bounds("message-$id")
            val action = bounds("action-$id")
            val start = if (withIcon) bounds("icon-$id").right + gap else line.left
            assertEquals("$id: the message starts after an occupied icon slot only", start, message.left, 1f)
            assertEquals("$id: the action ends the line", line.right, action.right, 1f)
            if (width == inline) {
                assertEquals("$id: one gap before the action", gap, action.left - message.right, 1f)
                assertTrue("$id: the action stays beside the message", action.top < message.bottom)
            } else {
                assertEquals("$id: the message takes the line", line.right, message.right, 1f)
                assertTrue("$id: the action moves under the message", action.top >= message.bottom - 1f)
            }
        }
    }

    /** In a horizontally scrolling parent the line has no width to share: it lays out inline at its content width. */
    @Test fun actionLineWithAnUnboundedWidth() {
        set {
            Column {
                for (withIcon in listOf(false, true)) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).testTag("line-$withIcon")) {
                        ActionLine(
                            icon = if (withIcon) {
                                { Box(Modifier.size(20.dp).testTag("icon-$withIcon")) }
                            } else null,
                            message = { Text("Sign-in refused", Modifier.testTag("message-$withIcon"), style = MaterialTheme.typography.bodyMedium) },
                            action = { TextButton(onClick = {}, modifier = Modifier.testTag("action-$withIcon")) { Text("Retry") } },
                        )
                    }
                }
            }
        }
        val gap = with(rule.density) { 8.dp.toPx() }
        for (withIcon in listOf(false, true)) {
            val line = bounds("line-$withIcon")
            val message = bounds("message-$withIcon")
            val action = bounds("action-$withIcon")
            val start = if (withIcon) bounds("icon-$withIcon").right + gap else line.left
            assertEquals("$withIcon: the message starts after an occupied icon slot only", start, message.left, 1f)
            assertEquals("$withIcon: one gap before the action", gap, action.left - message.right, 1f)
            assertTrue("$withIcon: the action stays beside the message", action.top < message.bottom)
            assertEquals("$withIcon: the line is as wide as its content", action.right, line.right, 1f)
        }
    }

    @Test fun markHasNoAccessibleName() {
        set {
            Column {
                Mark(96.dp, Modifier.testTag("mark"))
                EmptyState("No posts yet", "Posts on your site appear here.", mark = true)
            }
        }
        rule.onNodeWithTag("mark", useUnmergedTree = true).assertWidthIsEqualTo(96.dp)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
            .onChildren().assertCountEquals(0)
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("No posts yet").assertIsDisplayed()
    }

    @Test fun sendingSpinnerIsSilent() {
        set { StateChip(ChipKind.Sending, "Sending", null, Modifier.testTag("chip")) }
        val chip = bounds("chip")
        val label = rule.onNode(hasText("Sending"), useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        // The spinner's place stands before the label: 7 dp padding, the 12 sp spinner, 5 dp gap.
        val slot = with(rule.density) { 7.dp.toPx() + 12.sp.toDp().toPx() + 5.dp.toPx() }
        assertTrue("label at ${label.left - chip.left} px, expected at least $slot", label.left - chip.left >= slot - 1f)
        // The tree a screen reader reads: the chip says its label and nothing about progress.
        rule.onNodeWithText("Sending").assertIsDisplayed()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
    }

    /** The spinner stands in the icons' slot, so every kind's label starts at the same distance from the chip's edge. */
    @Test fun chipLabelsStartTogether() {
        set {
            Column {
                StateChip(ChipKind.Waiting, "Waiting for connection", WpisnikIcons.CloudOff, Modifier.testTag("waiting"))
                StateChip(ChipKind.Sending, "Sending", null, Modifier.testTag("sending"))
            }
        }
        val waiting = rule.onNode(hasText("Waiting for connection"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val sending = rule.onNode(hasText("Sending"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(waiting.left - bounds("waiting").left, sending.left - bounds("sending").left, 0.5f)
    }

    /** At twice the font size the icon grows with the label's drawn size and stays centred on its first line. */
    @Test fun chipIconCentredOnTheFirstLineAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        val chips = listOf(
            Triple(ChipKind.Waiting, "Waiting", WpisnikIcons.CloudOff),
            Triple(ChipKind.Sending, "Sending", null),
            Triple(ChipKind.Failed, "The server refused the post", WpisnikIcons.Problem),
        )
        set {
            Column(Modifier.width(240.dp)) {
                chips.forEachIndexed { i, (kind, label, icon) -> StateChip(kind, label, icon, Modifier.testTag("chip-$i")) }
            }
        }
        // The drawn icon or spinner itself, not the slot around it: a small or top-aligned one must fail.
        val drawn = rule.onAllNodesWithTag(CHIP_ICON_TAG, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        assertEquals(chips.size, drawn.size)
        val unit = with(rule.density) { 12.sp.toDp().toPx() } / 12
        chips.forEachIndexed { i, (kind, label, _) ->
            val node = rule.onNode(hasText(label), useUnmergedTree = true)
            val text = node.fetchSemanticsNode().boundsInRoot
            val layout = node.textLayout()
            val lineCentre = text.top + (layout.getLineTop(0) + layout.getLineBottom(0)) / 2
            val art = drawn.single { it.top >= bounds("chip-$i").top && it.bottom <= bounds("chip-$i").bottom }
            assertEquals("$label: icon centre against its first line", lineCentre, art.center.y, 1f)
            val side = unit * if (kind == ChipKind.Sending) 12 else 14
            assertEquals("$label: width", side, art.width, 1f)
            assertEquals("$label: height", side, art.height, 1f)
        }
    }

    /** The screenshot comparison tolerates more pixels than the ring has, so the ring's ink is counted here. */
    @Test fun sendingSpinnerDrawsARing() {
        rule.mainClock.autoAdvance = false // an endless animation only runs under a manual clock
        set { StateChip(ChipKind.Sending, "Sending", null) }
        rule.mainClock.advanceTimeBy(3000)
        rule.waitForIdle()
        val ring = rule.onNodeWithTag(CHIP_ICON_TAG, useUnmergedTree = true).captureToImage().asAndroidBitmap()
        val ground = ring.getPixel(0, 0) // a ring leaves its box's corners empty
        var ink = 0
        for (y in 0 until ring.height) for (x in 0 until ring.width) if (ring.getPixel(x, y) != ground) ink++
        val share = ink.toFloat() / (ring.width * ring.height)
        assertTrue("the ring's ink covers $share of its box", share in 0.25f..0.6f)
    }

    @Test fun authorDialogSaveRule() {
        val saved = mutableListOf<Pair<String, String>>()
        set {
            AuthorDialog(
                editKey = 1L, initialName = "", initialEmail = "", saving = false, failed = true,
                sentence = "Every post is saved under a name. Set yours once.",
                onDismiss = {}, onSave = { name, email -> saved += name to email },
            )
        }
        rule.onNode(hasText("Author") and isHeading()).assertIsDisplayed()
        rule.onNodeWithText("Every post is saved under a name. Set yours once.").assertIsDisplayed()
        rule.onNodeWithText("Could not save the author. Try again.").assertIsDisplayed()
        val save = rule.onNode(hasText("Save") and hasClickAction())
        save.assertIsNotEnabled()
        rule.onNodeWithTag("author-name").performTextReplacement("Ola")
        save.assertIsNotEnabled()
        rule.onNodeWithTag("author-email").performTextReplacement("ola.example.org")
        save.assertIsNotEnabled()
        rule.onNodeWithTag("author-email").performTextReplacement("ola@example.org")
        save.assertIsEnabled()
        rule.onNodeWithTag("author-name").performTextReplacement("   ")
        save.assertIsNotEnabled()
        rule.onNodeWithTag("author-name").performTextReplacement("Ola")
        save.assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(listOf("Ola" to "ola@example.org"), saved) }
    }

    @Test fun authorCancelWorksWhileSaving() {
        var dismissed = 0
        val saved = mutableListOf<Pair<String, String>>()
        set {
            AuthorDialog(
                editKey = 1L, initialName = "Ola", initialEmail = "ola@example.org", saving = true, failed = false,
                sentence = null, onDismiss = { dismissed++ }, onSave = { name, email -> saved += name to email },
            )
        }
        rule.onNodeWithTag("author-name").assertIsNotEnabled()
        rule.onNodeWithTag("author-email").assertIsNotEnabled()
        rule.onNode(hasText("Save") and hasClickAction()).assertIsNotEnabled()
        rule.onNodeWithText("Could not save the author. Try again.").assertDoesNotExist()
        rule.onNode(hasText("Cancel") and hasClickAction()).assertIsEnabled().performClick()
        rule.runOnIdle {
            assertEquals(1, dismissed)
            assertEquals(emptyList<Pair<String, String>>(), saved)
        }
    }

    /**
     * The Name field gets the first focus once per edit, asked inside the dialog where the field lives: when the dialog
     * opens with an empty name, not again after a recreation that found the user in Email, and not for a filled name.
     */
    @Test fun emptyNameGetsInitialFocusOnlyOncePerEdit() {
        val restoration = StateRestorationTester(rule)
        var edit by mutableStateOf(1L to "")
        restoration.setContent {
            WpisnikTheme(dark = false, dynamicColor = false) {
                AuthorDialog(
                    editKey = edit.first, initialName = edit.second, initialEmail = "", saving = false, failed = false,
                    sentence = null, onDismiss = {}, onSave = { _, _ -> },
                )
            }
        }
        val name = rule.onNodeWithTag("author-name")
        val email = rule.onNodeWithTag("author-email")
        name.assertIsFocused()
        email.performSemanticsAction(SemanticsActions.RequestFocus)
        email.assertIsFocused()
        restoration.emulateSavedInstanceStateRestore()
        name.assertIsNotFocused()
        // A new edit with a filled name asks for nothing.
        email.performSemanticsAction(SemanticsActions.RequestFocus)
        rule.runOnIdle { edit = 2L to "Ola" }
        name.assertIsNotFocused()
        email.assertIsFocused()
        // A new edit with an empty name gets its first focus.
        rule.runOnIdle { edit = 3L to "" }
        name.assertIsFocused()
    }

    /** A long site name stays whole on one line in Polish at twice the font size: the title shrinks instead of being cut. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun barTitleKeepsALongSiteNameWholeAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        val name = "blog.example.org"
        set {
            TopAppBar(
                title = { BarTitle(name, Modifier.testTag("title")) },
                modifier = Modifier.width(360.dp),
                navigationIcon = { BarButton(WpisnikIcons.Close, "Zamknij") },
                actions = {
                    BarButton(WpisnikIcons.Folder, "Foldery")
                    BarButton(WpisnikIcons.More, "Więcej opcji")
                },
                expandedHeight = AppBarHeight,
            )
        }
        val layout = rule.onNodeWithTag("title").textLayout()
        assertEquals(1, layout.lineCount)
        assertFalse("the title is cut", layout.hasVisualOverflow)
        assertFalse("the title is ellipsized", layout.isLineEllipsized(0))
        assertEquals(name.length, layout.getLineEnd(0, visibleEnd = true))
    }

    /** A title that fits is not shrunk: it is laid out exactly like titleLarge at 20 sp. */
    @Test fun barTitleThatFitsKeepsTwentySp() {
        set {
            Column(Modifier.width(360.dp)) {
                BarTitle("Settings", Modifier.testTag("title"))
                Text("Settings", Modifier.testTag("reference"), style = MaterialTheme.typography.titleLarge, maxLines = 1)
            }
        }
        val title = rule.onNodeWithTag("title").textLayout()
        val reference = rule.onNodeWithTag("reference").textLayout()
        assertEquals(20f, reference.layoutInput.style.fontSize.value, 0f)
        assertEquals(reference.size, title.size)
        assertEquals(reference.getLineRight(0), title.getLineRight(0), 0f)
    }

    /** A title that does not fit even at the floor stays on one line, is ellipsized and still says the whole string. */
    @Test fun barTitleBelowTheFloorIsEllipsizedWhole() {
        val name = "notes-from-the-coast-road.example.org"
        set { Box(Modifier.width(120.dp)) { BarTitle(name, Modifier.testTag("title")) } }
        val node = rule.onNodeWithTag("title")
        val layout = node.textLayout()
        assertEquals(1, layout.lineCount)
        assertTrue("the title is ellipsized", layout.isLineEllipsized(0))
        node.assertTextEquals(name)
    }

    @Composable
    private fun BarButton(icon: ImageVector, label: String) {
        IconButton(onClick = {}, modifier = Modifier.size(48.dp)) { Icon(icon, contentDescription = label) }
    }

    private fun bounds(tag: String): Rect = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun assertInside(what: String, inner: Rect, outer: Rect) {
        val slack = 0.5f
        assertTrue(
            "$what: $inner outside $outer",
            inner.left >= outer.left - slack && inner.right <= outer.right + slack &&
                inner.top >= outer.top - slack && inner.bottom <= outer.bottom + slack,
        )
    }
}
