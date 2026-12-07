package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Outline: hidden on the site or not in the queue. The filled kinds: a post that has not left the phone. */
enum class ChipKind { Outline, Waiting, Sending, Failed }

/**
 * A state chip (D.3): a label, not a control. The label may wrap; the chip then grows into a rounded rectangle and
 * nothing is clipped. The icon is sized in sp so it grows with the text, and stays on the first line.
 * Sending shows a silent progress indicator in place of [icon].
 */
@Composable
fun StateChip(kind: ChipKind, label: String, icon: ImageVector?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (kind) {
        ChipKind.Outline -> Color.Transparent to colors.onSurfaceVariant
        ChipKind.Waiting -> colors.surfaceContainerHighest to colors.onSurface
        ChipKind.Sending -> colors.primaryContainer to colors.onPrimaryContainer
        ChipKind.Failed -> colors.error to colors.onError
    }
    val density = LocalDensity.current
    val line = with(density) { 16.sp.toDp() }
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = container,
        contentColor = content,
        border = if (kind == ChipKind.Outline) BorderStroke(1.dp, colors.outline) else null,
    ) {
        Row(
            Modifier.heightIn(min = 24.dp).padding(start = 7.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.Top,
        ) {
            if (kind == ChipKind.Sending) {
                Box(Modifier.height(line).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(with(density) { 12.sp.toDp() }),
                        color = LocalContentColor.current,
                        strokeWidth = 2.dp,
                    )
                }
            } else if (icon != null) {
                Box(Modifier.height(line), contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(with(density) { 14.sp.toDp() }))
                }
            }
            Text(label, modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium)
        }
    }
}
