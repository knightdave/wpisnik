package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import kotlinx.coroutines.flow.collectLatest
import pl.rycerz.wpisnik.core.post.PictureGroup
import pl.rycerz.wpisnik.core.post.PictureLine
import pl.rycerz.wpisnik.core.post.PictureSpot
import kotlin.math.abs

/** What the writer holds: a picture in the text, or one in the strip at the end of the post. */
sealed interface PictureSource {
    data class InText(val line: PictureLine) : PictureSource
    /** In the draft's own photos. */
    data class New(val index: Int) : PictureSource
    /** In the strip of an opened post. */
    data class Original(val index: Int) : PictureSource
}

/** One picture on its way. Positions are in the [page], which does not scroll, so the finger's place outlives a scroll. */
internal class PictureDrag(private val density: Density, private val drop: (PictureSource, PictureSpot?) -> Unit) {
    class Held(val source: PictureSource, val picture: @Composable (Modifier) -> Unit)

    /** A null [spot] is the strip. [mark] is a line between two blocks, or a bar beside a picture. */
    class Target(val spot: PictureSpot?, val mark: Rect?)

    var held by mutableStateOf<Held?>(null)
        private set
    var finger by mutableStateOf(Offset.Zero)
        private set
    var target by mutableStateOf<Target?>(null)
        private set

    var page: LayoutCoordinates? = null
    var strip: LayoutCoordinates? = null
    /** The text inside the field's padding, with its [layout] and the pictures drawn in it. */
    var field: LayoutCoordinates? = null
    var layout: () -> TextLayoutResult? = { null }
    var known: Set<String> = emptySet()

    fun lift(source: PictureSource, picture: @Composable (Modifier) -> Unit, from: LayoutCoordinates, at: Offset) {
        held = Held(source, picture)
        move(from, at)
    }

    fun move(from: LayoutCoordinates, at: Offset) {
        finger = page?.takeIf { it.isAttached && from.isAttached }?.localPositionOf(from, at) ?: return
        aim()
    }

    fun finish() {
        val source = held?.source
        val goal = target
        cancel()
        if (source != null && goal != null) drop(source, goal.spot)
    }

    fun cancel() {
        held = null
        target = null
    }

    fun aim() {
        target = held?.let { find(it.source) }
    }

    private fun find(source: PictureSource): Target? = with(density) {
        val page = page?.takeIf { it.isAttached } ?: return null
        val end = strip?.takeIf { it.isAttached }
        if (end != null && finger.y >= page.localPositionOf(end, Offset.Zero).y) {
            return if (source is PictureSource.InText) Target(null, null) else null
        }
        val field = field?.takeIf { it.isAttached } ?: return null
        val result = layout() ?: return null
        val text = result.layoutInput.text.text
        val parsed = analysis(text)
        val groups = parsed.drawn(known)
        val at = field.localPositionOf(page, finger)
        val origin = page.localPositionOf(field, Offset.Zero)
        val width = field.size.width.toFloat()
        for (group in groups) group.lines.forEachIndexed { i, line ->
            val tile = with(PictureGrid) { tile(i, group.lines.size, width) }.translate(0f, result.topOf(group, groups, this))
            // The strips of a few dp above and below a grid lead to the places between the blocks.
            if (at.x in tile.left - 4.dp.toPx()..tile.right + 4.dp.toPx() && at.y in tile.top + 10.dp.toPx()..tile.bottom - 10.dp.toPx()) {
                if (source is PictureSource.InText && source.line == line) return null
                val after = at.x > tile.center.x
                val left = if (after) tile.right + 2.5.dp.toPx() else tile.left - 5.5.dp.toPx()
                return Target(PictureSpot.Beside(line.start, after),
                    Rect(left, tile.top, left + 3.dp.toPx(), tile.bottom).translate(origin))
            }
        }
        val halfLine = 12.dp.toPx()
        fun heightOf(gap: Int): Float {
            val group = groups.firstOrNull { it.start == gap }
            if (group != null) return result.topOf(group, groups, this) - halfLine
            if (text.substring(gap).isNotBlank()) {
                return result.topOf(gap) - if (gap == 0 || text[gap - 1] != '\n' || text.getOrNull(gap - 2) == '\n') halfLine else 0f
            }
            val last = text.trimEnd().length
            val above = groups.lastOrNull { it.end == last }
                ?: return result.getLineBottom(result.getLineForOffset(last)) + halfLine
            return result.topOf(above, groups, this) + PictureGrid.height(above.lines.size).toPx() + halfLine
        }
        val (gap, y) = parsed.gaps.map { it to heightOf(it) }.minByOrNull { abs(it.second - at.y) } ?: return null
        Target(PictureSpot.Gap(gap), Rect(0f, y - 1.5.dp.toPx(), width, y + 1.5.dp.toPx()).translate(origin))
    }
}

private fun TextLayoutResult.topOf(offset: Int): Float = getLineTop(getLineForOffset(offset))

/** Where the first row of the [group]'s tiles begins. */
internal fun TextLayoutResult.topOf(group: PictureGroup, groups: List<PictureGroup>, density: Density): Float =
    topOf(group.room(layoutInput.text).start) + with(density) { groups.gapAbove(group).toPx() }

/** A long press lifts the picture, a tap still opens it. */
@Composable
internal fun Modifier.holdToDrag(
    drag: PictureDrag, source: () -> PictureSource, enabled: Boolean, picture: @Composable (Modifier) -> Unit,
): Modifier {
    if (!enabled) return this
    val haptics = LocalHapticFeedback.current
    val lifted by rememberUpdatedState(source)
    val shown by rememberUpdatedState(picture)
    val own = remember { Own() }
    DisposableEffect(drag) { onDispose { if (own.holding) drag.cancel() } }
    return onPlaced { own.place = it }.pointerInput(drag) {
        detectDragGesturesAfterLongPress(
            onDragStart = { at ->
                val from = own.place ?: return@detectDragGesturesAfterLongPress
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                own.holding = true
                drag.lift(lifted(), shown, from, at)
            },
            onDragEnd = {
                own.holding = false
                drag.finish()
            },
            onDragCancel = {
                own.holding = false
                drag.cancel()
            },
        ) { change, _ ->
            change.consume()
            own.place?.let { drag.move(it, change.position) }
        }
    }
}

private class Own {
    var place: LayoutCoordinates? = null
    var holding = false
}

/** Over the page: the place the picture would take, and the picture under the finger. */
@Composable
internal fun DragLayer(drag: PictureDrag, scroll: ScrollState) {
    val held = drag.held ?: return
    val color = MaterialTheme.colorScheme.primary
    val density = LocalDensity.current
    LaunchedEffect(drag, scroll) {
        val (edge, step) = with(density) { 48.dp.toPx() to 8.dp.toPx() }
        // Near the top or the bottom the page moves until the finger leaves or the page ends.
        snapshotFlow {
            val height = drag.page?.size?.height ?: 0
            if (drag.finger.y < edge) -step else if (drag.finger.y > height - edge) step else 0f
        }.collectLatest { by ->
            while (by != 0f && scroll.scrollBy(by) != 0f) {
                drag.aim()
                withFrameNanos { }
            }
        }
    }
    Box(Modifier.fillMaxSize().testTag("picture-drag").clearAndSetSemantics {}.drawBehind {
        val mark = drag.target?.mark ?: return@drawBehind
        val end = Offset(if (mark.width > mark.height) mark.left else mark.center.x, if (mark.width > mark.height) mark.center.y else mark.top)
        drawRoundRect(color, mark.topLeft, mark.size, CornerRadius(1.5.dp.toPx()))
        drawCircle(color, 4.5.dp.toPx(), end)
    }, contentAlignment = AbsoluteAlignment.TopLeft) {
        val shape = RoundedCornerShape(12.dp)
        Box(
            Modifier.absoluteOffset { drag.finger.round() - Offset(52.dp.toPx(), 64.dp.toPx()).round() }.size(104.dp).rotate(-2f)
                .shadow(8.dp, shape).clip(shape).border(2.dp, MaterialTheme.colorScheme.surface, shape),
        ) { held.picture(Modifier.fillMaxSize()) }
    }
}
