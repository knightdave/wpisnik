package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.round
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.post.PostPictures
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons

/** The picture behind an address in the text. */
sealed interface TextPicture {
    data class New(val index: Int) : TextPicture
    /** One of the opened post's own pictures. */
    data class Original(val id: Int) : TextPicture
}

/** The pictures over the room [composerStyle] leaves for them. Lies on the text itself, inside the field's padding. */
@Composable
internal fun TextPictures(
    state: ComposerState, text: TextFieldState, enabled: Boolean, drag: PictureDrag, actions: PhotoActions,
    preview: PhotoPreview, originalPreview: OriginalPreview, modifier: Modifier,
) {
    val body = text.text.toString()
    val groups = analysis(body).drawn(state.pictures.keys)
    val lines = groups.flatMap { it.lines }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    SideEffect { drag.known = state.pictures.keys }

    @Composable
    fun Picture(url: String, modifier: Modifier) {
        when (val picture = state.pictures[url]) {
            is TextPicture.New -> state.photos.getOrNull(picture.index)?.let { preview(it, modifier) }
            is TextPicture.Original -> OriginalPicture(originalPreview(picture.id), modifier)
            null -> Unit
        }
    }
    Layout(
        content = {
            val up = stringResource(R.string.photo_up)
            val down = stringResource(R.string.photo_down)
            val end = stringResource(R.string.photo_end)
            lines.forEachIndexed { i, line -> key(line.url, lines.take(i).count { it.url == line.url }) {
                val source = PictureSource.InText(line)
                val picture: @Composable (Modifier) -> Unit = { Picture(line.url, it) }
                val held = (drag.held?.source as? PictureSource.InText)?.line == line
                WhenSeen { seen ->
                    PhotoTile("text-photo", i,
                        stringResource(R.string.photo_in_text, i + 1, lines.size),
                        stringResource(R.string.photo_remove_text, i + 1),
                        line.description, enabled = enabled,
                        open = { editing = line.url }, remove = { actions.removeInText(line) },
                        modifier = Modifier, faded = held,
                        gestures = Modifier.holdToDrag(drag, source, enabled, picture),
                        actions = if (!enabled) emptyList() else listOf(
                            CustomAccessibilityAction(up) { actions.step(line, null, false); true },
                            CustomAccessibilityAction(down) { actions.step(line, null, true); true },
                            CustomAccessibilityAction(end) { actions.toEnd(line, null); true },
                        ),
                    ) { if (seen) picture(it) }
                }
            } }
        },
        modifier.onPlaced { drag.field = it },
    ) { tiles, constraints ->
        val result = drag.layout()
        val width = constraints.maxWidth
        // The field and this layer can be a frame apart. Never put a picture over words.
        val places = if (result == null || result.layoutInput.text.text != body) null else groups.flatMap { group ->
            val top = result.topOf(group.room(body).start)
            group.lines.indices.map { i ->
                with(PictureGrid) { tile(i, group.lines.size, width.toFloat()) }.translate(0f, top)
            }
        }
        val placed = tiles.mapIndexed { i, tile ->
            val size = places?.getOrNull(i)?.size
            tile.measure(if (size == null) Constraints.fixed(0, 0) else Constraints.fixed(size.width.toInt(), size.height.toInt()))
        }
        layout(width, constraints.maxHeight) {
            if (places != null) placed.forEachIndexed { i, tile -> tile.place(places[i].topLeft.round()) }
        }
    }
    val open = lines.firstOrNull { it.url == editing }
    if (open == null) {
        // Moved to the strip or deleted. The sheet must not open again if the picture returns.
        if (state.loaded) SideEffect { editing = null }
        return
    }
    DescriptionSheet(open.url, open.description,
        describe = { actions.describeInText(open, it) }, close = { editing = null },
        moves = { description ->
            MoveButton(R.string.photo_up, WpisnikIcons.ChevronUp,
                PostPictures.step(body, open, down = false) != null) { actions.step(open, description, false) }
            MoveButton(R.string.photo_down, WpisnikIcons.ChevronDown) { actions.step(open, description, true) }
            MoveButton(R.string.photo_end, WpisnikIcons.ToEnd) { actions.toEnd(open, description) }
        },
    ) { Picture(open.url, it) }
}
