package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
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
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.theme.PostType
import pl.rycerz.wpisnik.ui.windowShot

/** The shared pieces on their own, so the visual review can judge them against the Home and tokens drawings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class PartsScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test fun chipsLight() = rule.shot("parts-chips-light") { Chips() }
    @Test fun chipsDark() = rule.shot("parts-chips-dark", dark = true) { Chips() }

    /** Twice the font size in the row of the card on Home (D.4): the long reason takes a second line inside its chip. */
    @Test fun chipsLarge() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("parts-chips-large") { Chips() }
        val label = rule.onNode(hasText(REFUSED), useUnmergedTree = true)
        val layout = label.textLayout()
        assertEquals(2, layout.lineCount)
        assertFalse(layout.hasVisualOverflow)
        val text = label.fetchSemanticsNode().boundsInRoot
        val chip = rule.onNodeWithTag(REFUSED_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue("$text inside $chip", text.left >= chip.left && text.right <= chip.right && text.top >= chip.top && text.bottom <= chip.bottom)
    }

    @Test fun markLight() = rule.shot("parts-mark-light") { Marks() }
    @Test fun markDark() = rule.shot("parts-mark-dark", dark = true) { Marks() }

    /** A menu over the card on Home in the dark palette: same colour as the card, its edge drawn by the border. */
    @Test fun menuDark() = rule.windowShot("parts-menu-dark", hasText(DISCARD), dark = true) { MenuOverCard() }

    /** The card on Home (D.4) holding every kind of state chip, one kind per line. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Chips() {
        val rows: List<List<Triple<ChipKind, String, ImageVector?>>> = listOf(
            listOf(
                Triple(ChipKind.Outline, "Draft", WpisnikIcons.Draft),
                Triple(ChipKind.Outline, "Unfinished", WpisnikIcons.Pen),
                Triple(ChipKind.Outline, "Not downloaded", WpisnikIcons.CloudOff),
            ),
            listOf(Triple(ChipKind.Waiting, "Waiting for connection", WpisnikIcons.CloudOff)),
            listOf(Triple(ChipKind.Sending, "Sending", null)),
            listOf(
                Triple(ChipKind.Failed, "Sign-in refused", WpisnikIcons.Problem),
                Triple(ChipKind.Failed, REFUSED, WpisnikIcons.Problem),
            ),
        )
        Page {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (row in rows) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        for ((kind, label, icon) in row) {
                            StateChip(kind, label, icon, if (label == REFUSED) Modifier.testTag(REFUSED_TAG) else Modifier)
                        }
                    }
                }
            }
        }
    }

    /** The empty Home's mark with its headline and sentence (D.7), then the smaller mark of Add your site. */
    @Composable
    private fun Marks() {
        val scheme = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth(), color = scheme.background, contentColor = scheme.onBackground) {
            Column(Modifier.padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                EmptyState(
                    headline = "No posts yet",
                    text = "Write the first one with the New post button, or pull down to check again.",
                    mark = true,
                )
                Box(Modifier.padding(top = 32.dp)) { Mark(64.dp) }
            }
        }
    }

    @Composable
    private fun MenuOverCard() {
        val scheme = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxSize(), color = scheme.background, contentColor = scheme.onBackground) {
            Column {
                Surface(
                    Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp).fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = scheme.surfaceContainer,
                    border = BorderStroke(1.dp, scheme.outlineVariant),
                ) {
                    Row(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp)) {
                        Text("Notes from the ferry deck", Modifier.weight(1f).padding(top = 12.dp), style = PostType.title)
                        Box {
                            IconButton(onClick = {}, modifier = Modifier.size(48.dp)) {
                                Icon(WpisnikIcons.More, contentDescription = "More options", tint = scheme.onSurfaceVariant)
                            }
                            WpisnikMenu(expanded = true, onDismiss = {}) {
                                DropdownMenuItem(
                                    text = { Text("Edit") },
                                    leadingIcon = { Icon(WpisnikIcons.Pen, contentDescription = null) },
                                    onClick = {},
                                )
                                DropdownMenuItem(
                                    text = { Text(DISCARD) },
                                    leadingIcon = { Icon(WpisnikIcons.Close, contentDescription = null) },
                                    onClick = {},
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /** The page with the card of D.4 on it: 12 dp outside, 16 inside, a 1 dp border. */
    @Composable
    private fun Page(content: @Composable () -> Unit) {
        val scheme = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth(), color = scheme.background, contentColor = scheme.onBackground) {
            Surface(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = scheme.surfaceContainer,
                border = BorderStroke(1.dp, scheme.outlineVariant),
                content = content,
            )
        }
    }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private companion object {
        const val REFUSED = "The server refused the post"
        const val REFUSED_TAG = "chip-refused"
        const val DISCARD = "Discard"
    }
}
