package pl.rycerz.wpisnik.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.ui.parts.textLayout
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme

/** Small enough that the preview takes two lines in 340 dp and is cut at three in 150 dp. */
private val SMALL = TextStyle(fontSize = 12.sp, lineHeight = 16.sp)
private const val WORDS = "The tyre gave up outside a village with one shop and no garage. The shop sold bread, nails and patches."

/** The whole-text check itself: what it lets through and what it refuses. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class TextsWholeTest {
    @get:Rule val rule = createComposeRule()

    private fun set(content: @Composable () -> Unit) = rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { content() } }

    private fun refused(vararg previews: Preview): String {
        val failure = runCatching { rule.assertTextsWhole(*previews) }.exceptionOrNull()
        assertNotNull("the check refuses this screen", failure)
        return failure!!.message.orEmpty()
    }

    private val preview = Preview(hasTestTag("preview"), WORDS, lines = 3)

    /** The same text with room enough: shown whole on fewer lines than its limit, it is not cut and needs no ellipsis. */
    @Test fun aPreviewThatFitsOnFewerLinesPasses() {
        set { Box(Modifier.width(340.dp)) { Text(WORDS, Modifier.testTag("preview"), maxLines = 3, overflow = TextOverflow.Ellipsis, style = SMALL) } }
        val layout = rule.onNode(hasTestTag("preview"), useUnmergedTree = true).textLayout()
        assertTrue("the control fits in fewer lines than its limit: ${layout.lineCount}", layout.lineCount < 3 && !layout.isLineEllipsized(layout.lineCount - 1))
        rule.assertTextsWhole(preview)
    }

    /** A declared preview that is found but has no measured text is never passed unchecked. */
    @Test fun aPreviewWithoutAMeasuredTextFails() {
        set { Box(Modifier.testTag("preview").semantics { text = AnnotatedString(WORDS) }) }
        val message = refused(preview)
        assertTrue(message, "measured" in message)
    }

    @Test fun aThreeLinePreviewAtItsLimitPasses() {
        set { Box(Modifier.width(150.dp)) { Text(WORDS, Modifier.testTag("preview"), maxLines = 3, overflow = TextOverflow.Ellipsis, style = SMALL) } }
        val layout = rule.onNode(hasTestTag("preview"), useUnmergedTree = true).textLayout()
        assertTrue("the preview is cut at its third line", layout.lineCount == 3 && layout.isLineEllipsized(2))
        rule.assertTextsWhole(preview)
    }

    @Test fun aThreeLinePreviewReducedToOneLineFails() {
        set { Box(Modifier.width(150.dp)) { Text(WORDS, Modifier.testTag("preview"), maxLines = 1, overflow = TextOverflow.Ellipsis, style = SMALL) } }
        val message = refused(preview)
        assertTrue(message, "limit" in message)
    }

    @Test fun theSameWordsInAnotherNodeAreNotExempt() {
        set {
            Column(Modifier.width(150.dp)) {
                Text(WORDS, Modifier.testTag("preview"), maxLines = 3, overflow = TextOverflow.Ellipsis, style = SMALL)
                Text(WORDS, maxLines = 3, overflow = TextOverflow.Ellipsis, style = SMALL)
            }
        }
        val message = refused(preview)
        assertTrue(message, "ellipsized" in message)
    }

    @Test fun aCropAtTheFoldOfAScrollAreaPasses() {
        set { Column(Modifier.height(90.dp).verticalScroll(rememberScrollState())) { repeat(8) { Text("Line $it of the list") } } }
        rule.assertTextsWhole()
    }

    @Test fun aCropInsideTheViewportOfAScrollAreaFails() {
        set {
            Column(Modifier.height(300.dp).verticalScroll(rememberScrollState())) {
                Text("Above the box")
                // A short clipping box with no semantics of its own hides the lower half of the label.
                Box(Modifier.height(10.dp).clipToBounds().wrapContentHeight(Alignment.Top, unbounded = true)) { Text("Half hidden") }
                Text("Below the box")
            }
        }
        val message = refused()
        assertTrue(message, "Half hidden" in message && "clipped" in message)
    }

    /** A label laid out wholly beyond its scroll viewport must not be drawn there: a viewport that does not clip fails. */
    @Test fun aLabelDrawnBeyondAViewportThatDoesNotClipFails() {
        set { Box(Modifier.height(50.dp).semantics { scrollBy { _, _ -> false } }) { Text("Beyond the viewport", Modifier.offset(y = 80.dp)) } }
        val message = refused()
        assertTrue(message, "Beyond the viewport" in message && "outside its viewport" in message)
    }

    @Test fun aClippedLabelBeyondItsViewportPasses() {
        set { Box(Modifier.height(50.dp).clipToBounds().semantics { scrollBy { _, _ -> false } }) { Text("Beyond the viewport", Modifier.offset(y = 80.dp)) } }
        rule.assertTextsWhole()
    }

    @Test fun twoTextsOnTopOfEachOtherFail() {
        set { Box { Text("First words"); Text("Second words") } }
        val message = refused()
        assertTrue(message, "overlaps" in message)
    }
}
