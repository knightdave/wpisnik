package pl.rycerz.wpisnik.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme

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

    @Test fun aThreeLinePreviewAtItsLimitPasses() {
        set { Box(Modifier.width(200.dp)) { Text(WORDS, Modifier.testTag("preview"), maxLines = 3, overflow = TextOverflow.Ellipsis) } }
        rule.assertTextsWhole(preview)
    }

    @Test fun aThreeLinePreviewReducedToOneLineFails() {
        set { Box(Modifier.width(200.dp)) { Text(WORDS, Modifier.testTag("preview"), maxLines = 1, overflow = TextOverflow.Ellipsis) } }
        val message = refused(preview)
        assertTrue(message, "limit" in message)
    }

    @Test fun theSameWordsInAnotherNodeAreNotExempt() {
        set {
            Column(Modifier.width(200.dp)) {
                Text(WORDS, Modifier.testTag("preview"), maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(WORDS, maxLines = 3, overflow = TextOverflow.Ellipsis)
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

    @Test fun twoTextsOnTopOfEachOtherFail() {
        set { Box { Text("First words"); Text("Second words") } }
        val message = refused()
        assertTrue(message, "overlaps" in message)
    }
}
