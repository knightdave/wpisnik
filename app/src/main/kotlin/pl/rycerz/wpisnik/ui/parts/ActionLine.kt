package pl.rycerz.wpisnik.ui.parts

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.dp

/**
 * An optional icon, a message and an action in one row while the message keeps at least half the row and its longest
 * word whole. Otherwise (large text on a narrow screen) the action moves under the message, at the end.
 * A gap is charged only for an icon that is there. With no bounded width the line stays inline at its content width.
 */
@Composable
fun ActionLine(icon: (@Composable () -> Unit)?, message: @Composable () -> Unit, action: @Composable () -> Unit) {
    val lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
    Layout(contents = listOf(icon ?: {}, message, action)) { (iconPart, messagePart, actionPart), constraints ->
        val gap = 8.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val iconPlaceable = iconPart.firstOrNull()?.measure(loose)
        // The icon's width and the gap after it, or nothing for an empty slot.
        val lead = iconPlaceable?.let { it.width + gap } ?: 0
        if (!constraints.hasBoundedWidth) {
            // No width to share (a horizontally scrolling parent): one line at the content's own width.
            val actionPlaceable = actionPart.single().measure(loose)
            val text = messagePart.single().measure(loose)
            val width = maxOf(lead + text.width + gap + actionPlaceable.width, constraints.minWidth)
            val height = maxOf(iconPlaceable?.height ?: 0, text.height, actionPlaceable.height)
            return@Layout layout(width, height) {
                iconPlaceable?.placeRelative(0, Alignment.CenterVertically.align(iconPlaceable.height, height))
                text.placeRelative(lead, Alignment.CenterVertically.align(text.height, height))
                actionPlaceable.placeRelative(width - actionPlaceable.width, Alignment.CenterVertically.align(actionPlaceable.height, height))
            }
        }
        val width = constraints.maxWidth
        val actionPlaceable = actionPart.single().measure(loose.copy(maxWidth = (width - lead).coerceAtLeast(0)))
        val messageItem = messagePart.single()
        val inlineWidth = (width - lead - actionPlaceable.width - gap).coerceAtLeast(0)
        val wordWidth = messageItem.minIntrinsicWidth(constraints.maxHeight)
        if (inlineWidth >= width / 2 && inlineWidth >= wordWidth) {
            val text = messageItem.measure(loose.copy(minWidth = inlineWidth, maxWidth = inlineWidth))
            val height = maxOf(iconPlaceable?.height ?: 0, text.height, actionPlaceable.height)
            layout(width, height) {
                iconPlaceable?.placeRelative(0, Alignment.CenterVertically.align(iconPlaceable.height, height))
                text.placeRelative(lead, Alignment.CenterVertically.align(text.height, height))
                actionPlaceable.placeRelative(width - actionPlaceable.width, Alignment.CenterVertically.align(actionPlaceable.height, height))
            }
        } else {
            val textWidth = (width - lead).coerceAtLeast(0)
            val text = messageItem.measure(loose.copy(minWidth = textWidth, maxWidth = textWidth))
            // The first line sits where a one-line message would sit beside the 48 dp action, the icon centred on it.
            val line = lineHeight.roundToPx()
            val top = ((48.dp.roundToPx() - line) / 2).coerceAtLeast(0)
            layout(width, top + text.height + actionPlaceable.height) {
                iconPlaceable?.placeRelative(0, top + ((line - iconPlaceable.height) / 2).coerceAtLeast(0))
                text.placeRelative(lead, top)
                actionPlaceable.placeRelative(width - actionPlaceable.width, top + text.height)
            }
        }
    }
}
