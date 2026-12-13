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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.assertTextsWhole
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.theme.PostType
import pl.rycerz.wpisnik.ui.windowShot

/** The shared pieces on their own, so the visual review can judge them against the Home and tokens drawings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class PartsScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test fun chipsLight() = rule.shot("parts-chips-light", atMillis = SPINNER_AT) { Chips() }
    @Test fun chipsDark() = rule.shot("parts-chips-dark", dark = true, atMillis = SPINNER_AT) { Chips() }

    /** Twice the font size in the row of the card on Home (D.4): the long reason takes a second line inside its chip. */
    @Test fun chipsLarge() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("parts-chips-large", atMillis = SPINNER_AT) { Chips() }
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

    // ---- The same pieces in Polish (the labels are the app's strings) and at twice the font size ----

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun chipsLightPolish() {
        rule.shot("parts-chips-light-pl", atMillis = SPINNER_AT) { Chips() }
        for (label in listOf("Szkic", "Niedokończony", "Nie pobrano", "Czeka na połączenie", "Wysyłanie", "Odmowa logowania", REFUSED_PL)) {
            rule.onNode(hasText(label), useUnmergedTree = true).assertExists()
        }
        rule.assertTextsWhole()
    }

    /** The font scale is set before the activity exists, as the composer's large pictures do it. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi", fontScale = 2f)
    fun chipsLargePolish() {
        rule.shot("parts-chips-large-pl", atMillis = SPINNER_AT) { Chips() }
        val label = rule.onNode(hasText(REFUSED_PL), useUnmergedTree = true)
        val layout = label.textLayout()
        // Polish says it in one line where English takes two (hasVisualOverflow is no test here: a one-line label that
        // does not fill its row reports the row's width as the paragraph's); the line ends inside the label's own box.
        assertEquals(1, layout.lineCount)
        assertTrue(layout.getLineRight(0) <= label.fetchSemanticsNode().size.width + 0.5f)
        val text = label.fetchSemanticsNode().boundsInRoot
        val chip = rule.onNodeWithTag(REFUSED_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue("$text inside $chip", text.left >= chip.left && text.right <= chip.right && text.top >= chip.top && text.bottom <= chip.bottom)
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun menuDarkPolish() {
        rule.windowShot("parts-menu-dark-pl", hasText("Usuń z telefonu"), dark = true) { MenuOverCard() }
        rule.onNode(hasText("Edytuj") and hasClickAction()).assertTarget48()
        rule.onNode(hasText("Usuń z telefonu") and hasClickAction()).assertTarget48()
        rule.assertTextsWhole()
    }

    /** The card on Home (D.4) holding every kind of state chip, one kind per line. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Chips() {
        val refused = stringResource(R.string.home_server_refused)
        val rows: List<List<Triple<ChipKind, String, ImageVector?>>> = listOf(
            listOf(
                Triple(ChipKind.Outline, stringResource(R.string.home_draft), WpisnikIcons.Draft),
                Triple(ChipKind.Outline, stringResource(R.string.home_unfinished), WpisnikIcons.Pen),
                Triple(ChipKind.Outline, stringResource(R.string.home_not_downloaded), WpisnikIcons.CloudOff),
            ),
            listOf(Triple(ChipKind.Waiting, stringResource(R.string.home_waiting), WpisnikIcons.CloudOff)),
            listOf(Triple(ChipKind.Sending, stringResource(R.string.home_sending), null)),
            listOf(
                Triple(ChipKind.Failed, stringResource(R.string.home_sign_in_refused), WpisnikIcons.Problem),
                Triple(ChipKind.Failed, refused, WpisnikIcons.Problem),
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
                            StateChip(kind, label, icon, if (label == refused) Modifier.testTag(REFUSED_TAG) else Modifier)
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
                                Icon(WpisnikIcons.More, contentDescription = stringResource(R.string.setup_more_options), tint = scheme.onSurfaceVariant)
                            }
                            WpisnikMenu(expanded = true, onDismiss = {}) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.home_edit)) },
                                    leadingIcon = { Icon(WpisnikIcons.Pen, contentDescription = null) },
                                    onClick = {},
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.home_discard)) },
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

    private companion object {
        const val REFUSED = "The server refused the post"
        const val REFUSED_PL = "Serwer odrzucił wpis"
        const val REFUSED_TAG = "chip-refused"
        const val DISCARD = "Discard"

        /** The spinner's keyframe peak: the Sending chip shows its ring nearly closed, not the first frame's speck. */
        const val SPINNER_AT = 3000L
    }
}
