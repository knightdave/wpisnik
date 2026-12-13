package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.background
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.photos.PhotoFailure
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons

typealias PhotoPreview = @Composable (DraftPhoto, Modifier) -> Unit

class PhotoActions(
    val choose: (camera: Boolean) -> Unit = {},
    val describe: (Int, String) -> Unit = { _, _ -> },
    val place: (Int, String) -> Unit = { _, _ -> },
    val remove: (Int) -> Unit = {},
    val returnPhoto: (Int) -> Unit = {},
    val undo: () -> Unit = {},
    val forget: (Long) -> Unit = {},
    val folders: () -> Unit = {},
    val dismiss: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhotoSheet(close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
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
internal fun PhotoSources(actions: PhotoActions, close: () -> Unit) {
    PhotoSheet(close) {
        @Composable
        fun Source(name: String, icon: ImageVector, camera: Boolean) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) {
                    close()
                    actions.choose(camera)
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
internal fun PhotoStrip(state: ComposerState, enabled: Boolean, actions: PhotoActions, preview: PhotoPreview) {
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    val colors = MaterialTheme.colorScheme
    val strip = state.photos.withIndex().filter { it.value.placement == null && it.index != state.missingPhoto }
    state.missingPhoto?.let { index ->
        val photo = state.photos[index]
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(stringResource(R.string.photo_missing, index + 1), color = colors.error,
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
            Text(stringResource(R.string.photo_unused, index + 1), style = MaterialTheme.typography.bodyMedium)
            if (photo.description.isNotBlank()) Text(photo.description, style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { actions.returnPhoto(index) }, enabled = enabled,
                    modifier = Modifier.testTag("photo-return-$index")) {
                    Text(stringResource(R.string.photo_return))
                }
                TextButton(onClick = { actions.remove(index) }, enabled = enabled,
                    modifier = Modifier.testTag("photo-unused-$index")) {
                    Text(stringResource(R.string.photo_remove, index + 1))
                }
            }
        }
    }
    if (strip.isNotEmpty()) {
        val scroll = rememberScrollState()
        var previousSize by remember { mutableIntStateOf(strip.size) }
        var undoOffset by rememberSaveable { mutableStateOf<Int?>(null) }
        LaunchedEffect(strip.size, state.removalId, state.importing) {
            // An import appends to the strip. Undo puts a photo back where it was removed.
            if (strip.size > previousSize) scroll.scrollTo(undoOffset ?: scroll.maxValue)
            if (state.removalId == null || state.importing) undoOffset = null
            previousSize = strip.size
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((index, photo) in strip) {
                val edit = stringResource(R.string.photo_description, index + 1)
                val label = listOf(edit, photo.description).filter { it.isNotBlank() }.joinToString(". ")
                Box(Modifier.size(84.dp)) {
                    Box(
                        Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(colors.surfaceContainer)
                            .testTag("photo-edit-$index").clickable(enabled, role = Role.Button) { editing = index }
                            .semantics { contentDescription = label },
                    ) {
                        preview(photo, Modifier.fillMaxSize())
                        if (state.missingPhoto != null || state.unusedPhotos.isNotEmpty()) {
                            Text((index + 1).toString(), Modifier.align(Alignment.TopStart).padding(5.dp)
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
                            Icon(if (photo.description.isBlank()) WpisnikIcons.Plus else WpisnikIcons.Check,
                                null, Modifier.size(12.dp), tint = Color.White)
                            Text(stringResource(R.string.photo_alt), color = Color.White,
                                style = MaterialTheme.typography.labelSmall, fontSize = 11.sp)
                        }
                    }
                    IconButton(
                        onClick = {
                            undoOffset = scroll.value
                            actions.remove(index)
                        },
                        enabled = enabled,
                        modifier = Modifier.align(Alignment.TopEnd).testTag("photo-remove-$index"),
                    ) {
                        Icon(WpisnikIcons.Close, stringResource(R.string.photo_remove, index + 1),
                            Modifier.size(24.dp).background(badge, CircleShape).padding(4.dp), tint = Color.White)
                    }
                }
            }
        }
    }
    if (state.importing || state.photoIssue != null) {
        PhotoNotice(state.photoIssue, PostPhotos.LIMIT - state.photos.size, actions)
    }
    editing?.let { index ->
        val photo = state.photos.getOrNull(index) ?: return@let
        if (photo.placement == null) DescriptionSheet(index, photo, actions, preview) { editing = null }
    }
}

@Composable
private fun PhotoNotice(issue: PhotoIssue?, room: Int, actions: PhotoActions) {
    val label = when (issue) {
        PhotoIssue.Folder -> R.string.photo_folder
        PhotoIssue.Limit -> if (room > 0) R.string.photo_room else R.string.photo_limit
        is PhotoIssue.Skipped -> null
        PhotoIssue.Read -> R.string.photo_failed
        PhotoIssue.Placement -> R.string.photo_placement
        null -> R.string.photo_adding
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        val style = MaterialTheme.typography.bodyMedium
        val ink = MaterialTheme.colorScheme.onSurfaceVariant
        if (label != null) Text(stringResource(label, room), style = style, color = ink)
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
            PhotoIssue.Read -> TextButton(onClick = { actions.choose(false) }) { Text(stringResource(R.string.photo_choose)) }
            PhotoIssue.Placement, PhotoIssue.Limit, is PhotoIssue.Skipped ->
                TextButton(onClick = actions.dismiss) { Text(stringResource(R.string.photo_dismiss)) }
            null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DescriptionSheet(
    index: Int, photo: DraftPhoto, actions: PhotoActions, preview: PhotoPreview, close: () -> Unit,
) {
    var description by rememberSaveable(index, photo.sha256) { mutableStateOf(photo.description) }
    val focus = remember { FocusRequester() }
    val finish = { actions.describe(index, description); close() }
    PhotoSheet(finish) {
        LaunchedEffect(focus) { focus.requestFocus() }
        preview(photo, Modifier.fillMaxWidth().height(144.dp).clip(RoundedCornerShape(12.dp)))
        OutlinedTextField(
            value = description,
            onValueChange = { description = it },
            label = { Text(stringResource(R.string.photo_describe)) },
            modifier = Modifier.padding(vertical = 12.dp).fillMaxWidth().focusRequester(focus).testTag("photo-description"),
            minLines = 2,
            maxLines = 5,
        )
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { close(); actions.place(index, description) }) {
                Text(stringResource(R.string.photo_place))
            }
            Button(onClick = finish) {
                Text(stringResource(R.string.folders_done))
            }
        }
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
