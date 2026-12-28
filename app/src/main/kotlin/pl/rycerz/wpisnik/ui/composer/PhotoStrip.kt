package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PictureLine
import pl.rycerz.wpisnik.core.post.PictureSpot
import pl.rycerz.wpisnik.photos.PhotoFailure
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons

sealed interface OriginalImage {
    data object Loading : OriginalImage
    data object Unavailable : OriginalImage
    class Ready(val bitmap: ImageBitmap) : OriginalImage
}

typealias OriginalPreview = @Composable (Int) -> OriginalImage
typealias PhotoPreview = @Composable (DraftPhoto, Modifier) -> Unit

class PhotoActions(
    val choose: (camera: Boolean, atCursor: Boolean) -> Unit = { _, _ -> },
    val describe: (Int, String) -> Unit = { _, _ -> },
    val place: (Int, String) -> Unit = { _, _ -> },
    val remove: (Int) -> Unit = {},
    val describeOriginal: (Int, String) -> Unit = { _, _ -> },
    val placeOriginal: (Int, String) -> Unit = { _, _ -> },
    val removeOriginal: (Int) -> Unit = {},
    val returnPhoto: (Int) -> Unit = {},
    /** Without a place the picture goes to the strip at the end. */
    val drop: (PictureSource, PictureSpot?) -> Unit = { _, _ -> },
    val describeInText: (PictureLine, String) -> Unit = { _, _ -> },
    val removeInText: (PictureLine) -> Unit = {},
    /** The text of an open sheet is kept with the move. The answer is where the line starts now, if still in the text. */
    val step: (PictureLine, description: String?, down: Boolean) -> Int? = { _, _, _ -> null },
    val toEnd: (PictureLine, description: String?) -> Unit = { _, _ -> },
    val undo: () -> Unit = {},
    val forget: (Long) -> Unit = {},
    val folders: () -> Unit = {},
    val dismiss: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerSheet(close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            content = content,
        )
    }
}

@Composable
internal fun PhotoSources(actions: PhotoActions, textFollows: Boolean, close: () -> Unit) {
    var atCursor by rememberSaveable { mutableStateOf(false) }
    ComposerSheet(close) {
        if (textFollows) SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            listOf(R.string.photo_at_end, R.string.photo_at_cursor).forEachIndexed { i, label ->
                SegmentedButton(atCursor == (i == 1), { atCursor = i == 1 }, SegmentedButtonDefaults.itemShape(i, 2)) {
                    Text(stringResource(label))
                }
            }
        }
        @Composable
        fun Source(name: String, icon: ImageVector, camera: Boolean) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) {
                    close()
                    actions.choose(camera, atCursor)
                }.padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null)
                Text(name, style = MaterialTheme.typography.bodyLarge)
            }
        }
        Source(stringResource(R.string.photo_choose), WpisnikIcons.Image, false)
        Source(stringResource(R.string.photo_take), WpisnikIcons.Camera, true)
    }
}

private val badge = Color(0xdb16262e)

@Composable
internal fun PhotoStrip(
    state: ComposerState, enabled: Boolean, drag: PictureDrag, actions: PhotoActions, preview: PhotoPreview,
    originalPreview: OriginalPreview,
) {
    var editingOriginal by rememberSaveable { mutableStateOf<Int?>(null) }
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    val colors = MaterialTheme.colorScheme
    val strip = state.photos.withIndex().filter { it.value.placement == null && it.index != state.missingPhoto }
    state.missingPhoto?.let { index ->
        val photo = state.photos[index]
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(stringResource(R.string.photo_missing, state.originals.size + index + 1), color = colors.error,
                style = MaterialTheme.typography.bodyMedium)
            if (photo.description.isNotBlank()) Text(photo.description, style = MaterialTheme.typography.bodySmall)
            if (state.missingInText) {
                Text(stringResource(R.string.photo_missing_line, photo.placement?.name.orEmpty()),
                    style = MaterialTheme.typography.bodySmall)
            } else {
                TextButton(onClick = { actions.remove(index) }, enabled = enabled,
                    modifier = Modifier.testTag("photo-forget-$index")) {
                    Text(stringResource(R.string.photo_remove_missing))
                }
            }
        }
    }
    if (state.missingPhoto == null && state.takenPhoto != null) {
        Text(stringResource(R.string.photo_taken, state.takenPhoto),
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = colors.error, style = MaterialTheme.typography.bodyMedium)
    }
    if (state.missingPhoto == null) for (index in state.unusedPhotos) {
        val photo = state.photos[index]
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(stringResource(R.string.photo_unused, state.originals.size + index + 1), style = MaterialTheme.typography.bodyMedium)
            if (photo.description.isNotBlank()) Text(photo.description, style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { actions.returnPhoto(index) }, enabled = enabled,
                    modifier = Modifier.testTag("photo-return-$index")) {
                    Text(stringResource(R.string.photo_return))
                }
                TextButton(onClick = { actions.remove(index) }, enabled = enabled,
                    modifier = Modifier.testTag("photo-unused-$index")) {
                    Text(stringResource(R.string.photo_remove, state.originals.size + index + 1))
                }
            }
        }
    }
    val size = strip.size + state.originals.size
    if (size > 0) {
        val scroll = rememberScrollState()
        var previousSize by remember { mutableIntStateOf(size) }
        var undoOffset by rememberSaveable { mutableStateOf<Int?>(null) }
        LaunchedEffect(size, state.removalId, state.importing) {
            // An import appends to the strip. Undo puts a photo back where it was removed.
            if (size > previousSize) scroll.scrollTo(undoOffset ?: scroll.maxValue)
            if (state.removalId == null || state.importing) undoOffset = null
            previousSize = size
        }
        AtTheEnd(drag) { Row(
            Modifier.fillMaxWidth().horizontalScroll(scroll).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((index, photo) in state.originals.withIndex()) key(photo.original) {
                val id = photo.original
                WhenSeen { seen ->
                    val result = if (seen || editingOriginal == id) originalPreview(id) else OriginalImage.Loading
                    val open = { editingOriginal = id }
                    val remove = { undoOffset = scroll.value; actions.removeOriginal(index) }
                    val source = PictureSource.Original(index)
                    val picture: @Composable (Modifier) -> Unit = { OriginalPicture(result, it, "original-loading-$index") }
                    val gestures = Modifier.holdToDrag(drag, { source }, enabled, picture)
                    if (result == OriginalImage.Unavailable) UnavailablePhoto(index, photo.description, enabled, open, remove, gestures)
                    else StripTile("original", index, index + 1, photo.description, false, enabled, open, remove,
                        drag.held?.source == source, gestures, picture)
                    if (editingOriginal == id) {
                        DescriptionSheet(id, photo.description,
                            describe = { actions.describeOriginal(index, it) },
                            place = { actions.placeOriginal(index, it) },
                            close = { editingOriginal = null },
                        ) { OriginalPicture(result, it) }
                    }
                }
            }
            for ((index, photo) in strip) {
                WhenSeen { seen ->
                    val source = PictureSource.New(index)
                    val picture: @Composable (Modifier) -> Unit = { if (seen) preview(photo, it) }
                    StripTile("photo", index, state.originals.size + index + 1, photo.description,
                        state.missingPhoto != null || state.unusedPhotos.isNotEmpty(), enabled,
                        open = { editing = index }, remove = { undoOffset = scroll.value; actions.remove(index) },
                        drag.held?.source == source, Modifier.holdToDrag(drag, { source }, enabled, picture), picture)
                }
            }
        } }
    } else if (drag.held != null) AtTheEnd(drag) {
        Text(stringResource(R.string.photo_drop_end), Modifier.padding(horizontal = 16.dp).fillMaxWidth().heightIn(min = 84.dp)
            .wrapContentHeight(), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
    if (state.importing || state.photoIssue != null) {
        PhotoNotice(state.photoIssue, (state.photoLimit - state.photos.size - state.originalCount).coerceAtLeast(0), state.photoLimit, actions)
    }
    editing?.let { index ->
        val photo = state.photos.getOrNull(index) ?: return@let
        if (photo.placement == null) DescriptionSheet(index to photo.sha256, photo.description,
            describe = { actions.describe(index, it) }, place = { actions.place(index, it) }, close = { editing = null },
        ) { preview(photo, it) }
    }
}

/** A full post would otherwise load every photo in its strip at once. */
@Composable
internal fun WhenSeen(content: @Composable (Boolean) -> Unit) {
    var seen by remember { mutableStateOf(false) }
    Box(Modifier.onGloballyPositioned { if (!seen && !it.boundsInWindow().isEmpty) seen = true }) { content(seen) }
}

/** The strip under its name, and the place to drop a picture of the text. */
@Composable
private fun AtTheEnd(drag: PictureDrag, content: @Composable () -> Unit) {
    val chosen = drag.target?.let { it.spot == null } == true
    val outline = MaterialTheme.colorScheme.primary
    DisposableEffect(drag) { onDispose { drag.strip = null } }
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).onPlaced { drag.strip = it }.testTag("photos-at-end")
        .then(if (chosen) Modifier.padding(horizontal = 8.dp).border(2.dp, outline, RoundedCornerShape(12.dp)) else Modifier)) {
        Text(stringResource(R.string.photo_strip), Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        content()
    }
}

@Composable
internal fun OriginalPicture(result: OriginalImage, modifier: Modifier, loadingTag: String = "original-loading") {
    when (result) {
        is OriginalImage.Ready -> Image(result.bitmap, null, modifier, contentScale = ContentScale.Crop)
        OriginalImage.Loading -> Box(modifier, contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp).testTag(loadingTag))
        }
        OriginalImage.Unavailable -> Box(modifier, contentAlignment = Alignment.Center) {
            Icon(WpisnikIcons.Image, stringResource(R.string.composer_unavailable_photo),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StripTile(
    tag: String, index: Int, number: Int, description: String, numbered: Boolean, enabled: Boolean,
    open: () -> Unit, remove: () -> Unit, faded: Boolean, gestures: Modifier, preview: @Composable (Modifier) -> Unit,
) = PhotoTile(tag, index, stringResource(R.string.photo_description, number), stringResource(R.string.photo_remove, number),
    description, number.takeIf { numbered }, enabled, open, remove, Modifier.size(84.dp), gestures, faded, preview = preview)

/** Fills the size [modifier] or its parent gives it. The [gestures] come before the tap, so a held picture does not open. */
@Composable
internal fun PhotoTile(
    tag: String, index: Int, edit: String, removal: String, description: String, number: Int? = null,
    enabled: Boolean, open: () -> Unit, remove: () -> Unit, modifier: Modifier = Modifier, gestures: Modifier = Modifier,
    faded: Boolean = false, actions: List<CustomAccessibilityAction> = emptyList(), preview: @Composable (Modifier) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val label = listOf(edit, description).filter { it.isNotBlank() }.joinToString(". ")
    Box(modifier.alpha(if (faded) 0.3f else 1f)) {
        Box(
            Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(colors.surfaceContainer)
                .testTag("$tag-edit-$index").clickable(enabled, role = Role.Button, onClick = open)
                .semantics {
                    contentDescription = label
                    if (actions.isNotEmpty()) customActions = actions
                }.then(gestures),
        ) {
            preview(Modifier.fillMaxSize())
            if (number != null) {
                Text(number.toString(), Modifier.align(Alignment.TopStart).padding(5.dp)
                    .background(badge, RoundedCornerShape(5.dp)).padding(horizontal = 5.dp)
                    .clearAndSetSemantics {}, color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
            Row(
                Modifier.align(Alignment.BottomStart).padding(5.dp)
                    .background(badge, RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 2.dp)
                    .clearAndSetSemantics {},
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(if (description.isBlank()) WpisnikIcons.Plus else WpisnikIcons.Check,
                    null, Modifier.size(12.dp), tint = Color.White)
                Text(stringResource(R.string.photo_alt), color = Color.White,
                    style = MaterialTheme.typography.labelSmall, fontSize = 11.sp)
            }
        }
        IconButton(
            onClick = remove,
            enabled = enabled,
            modifier = Modifier.align(Alignment.TopEnd).testTag("$tag-remove-$index"),
        ) {
            Icon(WpisnikIcons.Close, removal,
                Modifier.size(24.dp).background(badge, CircleShape).padding(4.dp), tint = Color.White)
        }
    }
}

@Composable
private fun UnavailablePhoto(
    index: Int, description: String, enabled: Boolean, open: () -> Unit, remove: () -> Unit, gestures: Modifier,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val label = stringResource(R.string.photo_description, index + 1)
    val width = if (LocalDensity.current.fontScale > 1.3f) 268.dp else 216.dp
    Row(
        Modifier.width(width).heightIn(min = 84.dp).clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).testTag("original-edit-$index")
                .clickable(enabled, role = Role.Button, onClickLabel = label, onClick = open).then(gestures)
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(WpisnikIcons.Image, null, tint = muted)
            Column(Modifier.padding(start = 8.dp)) {
                if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.composer_unavailable_photo), style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
        IconButton(onClick = remove, enabled = enabled, modifier = Modifier.testTag("original-remove-$index")) {
            Icon(WpisnikIcons.Close, stringResource(R.string.photo_remove, index + 1))
        }
    }
}

@Composable
private fun PhotoNotice(issue: PhotoIssue?, room: Int, limit: Int, actions: PhotoActions) {
    val label = when (issue) {
        PhotoIssue.Limit -> if (room > 0) stringResource(R.string.photo_room, room, limit) else stringResource(R.string.photo_limit, limit)
        PhotoIssue.Folder -> stringResource(R.string.photo_folder)
        is PhotoIssue.Skipped -> null
        PhotoIssue.Read -> stringResource(R.string.photo_failed)
        PhotoIssue.Placement -> stringResource(R.string.photo_placement)
        null -> stringResource(R.string.photo_adding)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        val style = MaterialTheme.typography.bodyMedium
        val ink = MaterialTheme.colorScheme.onSurfaceVariant
        if (label != null) Text(label, style = style, color = ink)
        if (issue is PhotoIssue.Skipped) for ((position, reason) in issue.reasons) {
            val message = if (issue.selected == 0) when (reason) {
                PhotoFailure.Read -> R.string.photo_failed
                PhotoFailure.Save -> R.string.photo_camera_save
                PhotoFailure.Total -> R.string.photo_camera_total
            } else when (reason) {
                PhotoFailure.Read -> R.string.photo_skip_read
                PhotoFailure.Save -> R.string.photo_skip_save
                PhotoFailure.Total -> R.string.photo_skip_total
            }
            Text(stringResource(message, position, issue.selected), style = style, color = ink)
        }
        when (issue) {
            PhotoIssue.Folder -> TextButton(onClick = actions.folders) { Text(stringResource(R.string.settings_folders)) }
            PhotoIssue.Read -> TextButton(onClick = { actions.choose(false, false) }) { Text(stringResource(R.string.photo_choose)) }
            PhotoIssue.Placement, PhotoIssue.Limit, is PhotoIssue.Skipped ->
                TextButton(onClick = actions.dismiss) { Text(stringResource(R.string.photo_dismiss)) }
            null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DescriptionSheet(
    id: Any, initial: String, describe: (String) -> Unit, place: ((String) -> Unit)? = null, close: () -> Unit,
    moves: (@Composable FlowRowScope.(String) -> Unit)? = null, preview: @Composable (Modifier) -> Unit,
) {
    var description by rememberSaveable(id) { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val finish = { describe(description); close() }
    ComposerSheet(finish) {
        LaunchedEffect(focus) { focus.requestFocus() }
        preview(Modifier.fillMaxWidth().height(144.dp).clip(RoundedCornerShape(12.dp)))
        OutlinedTextField(
            value = description,
            onValueChange = { description = it },
            label = { Text(stringResource(R.string.photo_describe)) },
            modifier = Modifier.padding(vertical = 12.dp).fillMaxWidth().focusRequester(focus).testTag("photo-description"),
            minLines = 2,
            maxLines = 5,
        )
        if (moves != null) FlowRow(
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) { moves(description) }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (place != null) TextButton(onClick = { close(); place(description) }) {
                Text(stringResource(R.string.photo_place))
            }
            Button(onClick = finish) {
                Text(stringResource(R.string.folders_done))
            }
        }
    }
}

@Composable
internal fun MoveButton(label: Int, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(onClick, enabled = enabled, contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary)) {
        Icon(icon, null, Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(label))
    }
}

@Composable
internal fun RemovalBar(id: Long, actions: PhotoActions) {
    val time = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
        5000L, containsIcons = false, containsText = true, containsControls = true,
    ) ?: 5000L
    val forget by rememberUpdatedState(actions.forget)
    LaunchedEffect(id) {
        delay(time)
        forget(id)
    }
    Snackbar(
        modifier = Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        action = {
            TextButton(onClick = actions.undo) {
                Text(stringResource(R.string.home_undo), color = MaterialTheme.colorScheme.inversePrimary)
            }
        },
    ) { Text(stringResource(R.string.photo_removed)) }
}
