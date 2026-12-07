package pl.rycerz.wpisnik.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertiesAndroid
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import pl.rycerz.wpisnik.ui.parts.textLayout
import kotlin.math.abs

/**
 * The hairlines of [color] in this image that stop 16 dp short of both edges (D.16), as ranges of pixel rows.
 * A row counts when the whole inset span has the colour and both gutters do not, so a full-width divider is no rule.
 */
internal fun ImageBitmap.insetRules(color: Color, density: Density): List<IntRange> = lines(color, density, insetOnly = true)

/** Every hairline of [color] in this image that spans at least the inset width, inset or full width, as ranges of pixel rows. */
internal fun ImageBitmap.hairlines(color: Color, density: Density): List<IntRange> = lines(color, density, insetOnly = false)

private fun ImageBitmap.lines(color: Color, density: Density, insetOnly: Boolean): List<IntRange> {
    val pixels = toPixelMap()
    val inset = with(density) { 16.dp.roundToPx() }
    fun near(c: Color) = abs(c.red - color.red) < 0.02f && abs(c.green - color.green) < 0.02f && abs(c.blue - color.blue) < 0.02f
    val ruled = (0 until height).filter { y ->
        (inset + 2 until width - inset - 2).all { x -> near(pixels[x, y]) } &&
            (!insetOnly || (!near(pixels[inset / 2, y]) && !near(pixels[width - inset / 2, y])))
    }
    val runs = mutableListOf<IntRange>()
    for (y in ruled) {
        val last = runs.lastOrNull()
        if (last != null && last.last == y - 1) runs[runs.size - 1] = last.first..y else runs += y..y
    }
    return runs
}

/** Rows of one group touch: nothing, no rule and no gap, stands between two neighbours. */
internal fun assertTouching(what: String, rows: List<Rect>) {
    rows.zipWithNext().forEach { (upper, lower) -> assertEquals("$what: $upper then $lower", upper.bottom, lower.top, 0.5f) }
}

/** The panel of the one open WpisnikDialog: the node inside the dialog window that exports test tags. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun ComposeTestRule.dialogPanel(): SemanticsNodeInteraction = onNode(
    SemanticsMatcher.expectValue(SemanticsPropertiesAndroid.TestTagsAsResourceId, true) and hasAnyAncestor(isDialog()),
    useUnmergedTree = true,
)

/**
 * The open dialog is the shared one: 20 dp gutters on both sides of its window, and the panel's ground, sampled inside
 * its top padding, is [ground]. Returns the panel's width in dp.
 */
internal fun ComposeTestRule.assertSharedDialog(ground: Color): Float {
    val window = onNode(isDialog()).fetchSemanticsNode()
    val panel = dialogPanel().fetchSemanticsNode()
    val density = panel.layoutInfo.density
    val gutter = with(density) { 20.dp.toPx() }
    assertEquals("start gutter", gutter, panel.boundsInRoot.left - window.boundsInRoot.left, 1f)
    assertEquals("end gutter", gutter, window.boundsInRoot.right - panel.boundsInRoot.right, 1f)
    val image = onNode(isDialog()).captureToImage().toPixelMap()
    val x = (panel.boundsInRoot.left - window.boundsInRoot.left + with(density) { 32.dp.toPx() }).toInt()
    val y = (panel.boundsInRoot.top - window.boundsInRoot.top + with(density) { 10.dp.toPx() }).toInt()
    assertEquals("the dialog's ground", ground, image[x, y])
    return with(density) { panel.boundsInRoot.width.toDp().value }
}

/**
 * The button labelled [label], scrolled into view, is whole and inside the dialog's panel: neither of its sides is
 * clipped, it lies within the panel, and its label is laid out without overflow.
 */
internal fun ComposeTestRule.assertInsidePanel(label: String) {
    val button = onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog())).performScrollTo().assertTarget48()
    val node = button.fetchSemanticsNode()
    val panel = dialogPanel().fetchSemanticsNode().boundsInRoot
    val shown = node.boundsInRoot
    assertEquals("$label is not cut across: $shown", node.size.width.toFloat(), shown.width, 1f)
    assertEquals("$label is not cut down: $shown", node.size.height.toFloat(), shown.height, 1f)
    assertTrue(
        "$label $shown outside the panel $panel",
        shown.left >= panel.left - 0.5f && shown.right <= panel.right + 0.5f && shown.top >= panel.top - 0.5f && shown.bottom <= panel.bottom + 0.5f,
    )
    // The label: every character laid out, nothing cut by its height, and its node whole inside the button.
    // (Not hasVisualOverflow: for a wrap-content label that also reports the paragraph being narrower than its constraint.)
    val textNode = onNode(hasText(label) and hasAnyAncestor(isDialog()) and !hasClickAction(), useUnmergedTree = true)
    val text = textNode.textLayout()
    assertFalse("$label is cut by its height", text.didOverflowHeight)
    assertEquals("$label is laid out whole", label.length, text.getLineEnd(text.lineCount - 1, visibleEnd = true))
    val labelBounds = textNode.fetchSemanticsNode().boundsInRoot
    assertTrue(
        "$label's text $labelBounds is not whole inside its button $shown",
        labelBounds.width >= text.size.width - 1f && labelBounds.height >= text.size.height - 1f &&
            labelBounds.left >= shown.left - 0.5f && labelBounds.right <= shown.right + 0.5f,
    )
}

/** The open dialog names itself: the dialog role, a pane title that is its own [title], and that title as a heading. */
internal fun ComposeTestRule.assertNamedDialog(title: String) {
    onNode(isDialog()).assertExists()
    onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title) and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertExists()
    onNode(hasText(title) and isHeading() and hasAnyAncestor(isDialog())).assertExists()
}

/** The open dialog's title is laid out without overflow. */
internal fun ComposeTestRule.assertDialogTitleWhole(title: String) {
    val node = onNode(hasText(title) and isHeading() and hasAnyAncestor(isDialog()), useUnmergedTree = true)
    val layout = node.textLayout()
    assertFalse("$title is cut by its height", layout.didOverflowHeight)
    val shown = node.fetchSemanticsNode().boundsInRoot
    assertTrue("$title is not clipped: $shown, ${layout.size}", shown.width >= layout.size.width - 1f && shown.height >= layout.size.height - 1f)
    assertEquals("$title is laid out whole", title.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
}
