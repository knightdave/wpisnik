package pl.rycerz.wpisnik.ui.composer

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The editor's drawing of pictures that stand together: two in a row and an odd last one alone, as the site shows them. */
internal object PictureGrid {
    private val pair = 112.dp
    private val wide = 168.dp
    private val gap = 8.dp

    fun height(count: Int): Dp = pair * (count / 2) + wide * (count % 2) + gap * ((count + 1) / 2 - 1)

    /** In pixels, below the top of the group. */
    fun Density.tile(index: Int, count: Int, width: Float): Rect {
        val top = (pair + gap).toPx() * (index / 2)
        if (index == count - 1 && count % 2 == 1) return Rect(0f, top, width, top + wide.toPx())
        val size = (width - gap.toPx()) / 2
        val left = if (index % 2 == 0) 0f else size + gap.toPx()
        return Rect(left, top, left + size, top + pair.toPx())
    }
}
