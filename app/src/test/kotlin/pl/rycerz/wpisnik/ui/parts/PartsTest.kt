package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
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
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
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

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }
}
