package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import pl.rycerz.wpisnik.core.post.PictureLine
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
    // The same photo can stand in the text twice.
    val lines = groups.flatMap { it.lines }
    val names = lines.mapIndexed { i, line -> "${lines.take(i).count { it.url == line.url }} ${line.url}" }
    // Where the open picture's line starts. The text only changes through its sheet meanwhile.
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    SideEffect { drag.known = state.pictures.keys }

    Layout(
        content = {
            lines.forEachIndexed { i, line -> key(names[i]) {
                // Typing above moves every line. The tile reads its place only when it is used.
                val own = remember { mutableStateOf(line) }.apply { value = line }
                TextTile(i, lines.size, line.description, i > 0 || groups[0].lines.size > 1 || body.take(line.start).isNotBlank(), own, enabled, drag, actions,
                    open = { editing = own.value.start }, picture = pictureAt(line.url, state, preview, originalPreview))
            } }
        },
        modifier.onPlaced { drag.field = it },
    ) { tiles, constraints ->
        val result = drag.layout()
        val width = constraints.maxWidth
        // The field and this layer can be a frame apart. Never put a picture over words.
        val places = if (result == null || result.layoutInput.text.text != body) null else groups.flatMap { group ->
            val top = result.topOf(group, groups, this)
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
    val open = lines.firstOrNull { it.start == editing }
    if (open == null) {
        // Moved to the strip or deleted. The sheet must not open again if the picture returns.
        if (state.loaded) SideEffect { editing = null }
        return
    }
    DescriptionSheet(open.start, open.description,
        // A tap can still move the picture while the sheet slides away. Its words are saved with that move.
        describe = { if (editing == open.start) actions.describeInText(open, it) }, close = { editing = null },
        moves = { description ->
            MoveButton(R.string.photo_up, WpisnikIcons.ChevronUp,
                PostPictures.step(body, open, down = false, state.pictures.keys::contains) != null) { editing = actions.step(open, description, false) }
            MoveButton(R.string.photo_down, WpisnikIcons.ChevronDown) { editing = actions.step(open, description, true) }
            MoveButton(R.string.photo_end, WpisnikIcons.ToEnd) { editing = null; actions.toEnd(open, description) }
        },
        preview = pictureAt(open.url, state, preview, originalPreview),
    )
}

/** Stays the same while the picture does, so typing elsewhere does not draw it again. */
@Composable
private fun pictureAt(
    url: String, state: ComposerState, preview: PhotoPreview, originalPreview: OriginalPreview,
): @Composable (Modifier) -> Unit {
    val picture = state.pictures[url]
    val photo = (picture as? TextPicture.New)?.let { state.photos.getOrNull(it.index) }
    return remember(picture, photo, preview, originalPreview) {
        { modifier ->
            if (photo != null) preview(photo, modifier)
            else if (picture is TextPicture.Original) OriginalPicture(originalPreview(picture.id), modifier)
        }
    }
}

@Composable
private fun TextTile(
    index: Int, count: Int, description: String, canRise: Boolean, line: State<PictureLine>, enabled: Boolean,
    drag: PictureDrag, actions: PhotoActions, open: () -> Unit, picture: @Composable (Modifier) -> Unit,
) = WhenSeen { seen ->
    val up = stringResource(R.string.photo_up)
    val down = stringResource(R.string.photo_down)
    val end = stringResource(R.string.photo_end)
    val held by remember { derivedStateOf { (drag.held?.source as? PictureSource.InText)?.line == line.value } }
    PhotoTile("text-photo", index, stringResource(R.string.photo_in_text, index + 1, count),
        stringResource(R.string.photo_remove_text, index + 1), description, enabled = enabled,
        open = open, remove = { actions.removeInText(line.value) }, faded = held,
        gestures = Modifier.holdToDrag(drag, { PictureSource.InText(line.value) }, enabled, picture),
        actions = if (!enabled) emptyList() else listOfNotNull(
            CustomAccessibilityAction(up) { actions.step(line.value, null, false); true }.takeIf { canRise },
            CustomAccessibilityAction(down) { actions.step(line.value, null, true); true },
            CustomAccessibilityAction(end) { actions.toEnd(line.value, null); true },
        ),
    ) { if (seen) picture(it) }
}
