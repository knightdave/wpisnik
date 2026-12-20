package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The tag of a chip's icon or spinner, for layout tests. */
internal const val CHIP_ICON_TAG = "state-chip-icon"

/** Outline: hidden on the site or not in the queue. The filled kinds: a post that has not left the phone. */
enum class ChipKind { Outline, Waiting, Scheduled, Sending, Failed }

/**
 * A state chip (D.3): a label, not a control. The label may wrap; the chip then grows into a rounded rectangle and
 * nothing is clipped. The icon grows with the label's drawn size and stays centred on the first line.
 * Sending shows a silent progress indicator in place of [icon].
 */
@Composable
fun StateChip(kind: ChipKind, label: String, icon: ImageVector?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (kind) {
        ChipKind.Outline -> Color.Transparent to colors.onSurfaceVariant
        ChipKind.Waiting -> colors.surfaceContainerHighest to colors.onSurface
        ChipKind.Scheduled -> colors.tertiaryContainer to colors.onTertiaryContainer
        ChipKind.Sending -> colors.primaryContainer to colors.onPrimaryContainer
        ChipKind.Failed -> colors.error to colors.onError
    }
    val density = LocalDensity.current
    // One unit of the label's drawn size: large text scales non-linearly, so 14.sp and 16.sp would not grow with the
    // 12 sp label. The slot is one label line high and as wide as the icon, so every kind's label starts together.
    val unit = with(density) { 12.sp.toDp() } / 12
    val line = unit * 16
    val slot = unit * 14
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
                Box(Modifier.size(width = slot, height = line).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        modifier = Modifier.testTag(CHIP_ICON_TAG).size(with(density) { 12.sp.toDp() }),
                        color = LocalContentColor.current,
                        strokeWidth = 2.dp,
                    )
                }
            } else if (icon != null) {
                Box(Modifier.size(width = slot, height = line), contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, modifier = Modifier.testTag(CHIP_ICON_TAG).size(slot))
                }
            }
            Text(label, modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium)
        }
    }
}
