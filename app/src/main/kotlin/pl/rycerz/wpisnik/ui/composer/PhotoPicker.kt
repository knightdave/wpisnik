package pl.rycerz.wpisnik.ui.composer

import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.TakePicture
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.photos.PhotoInputs
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons

/** Restore a pending choice with its editor. Only Send later can turn it into a queued time. */
internal class PhotoRequestState(private val saved: SavedStateHandle) : ViewModel() {
    val waiting get() = saved.contains("request")
    val draftId get() = saved.get<String>("draft")
    val chosenTime get() = saved.get<String>("chosenTime")?.let { OffsetDateTime.parse(it) }
    private val cursor get() = saved.get<Int>("cursor")
    private val cameraId get() = saved.get<String>("request")?.ifEmpty { null }

    class Result(val draftId: String?, val cameraId: String?, val images: List<Uri>?, val ok: Boolean, val cursor: Int?)
    var result by mutableStateOf<Result?>(null)
        private set

    fun start(request: PickerRequest, cameraId: String?) {
        saved["draft"] = request.draftId
        saved["chosenTime"] = request.chosenTime?.toString()
        saved["cursor"] = request.cursor
        saved["request"] = cameraId.orEmpty()
    }

    fun receive(images: List<Uri>? = null, ok: Boolean = true) {
        if (waiting && result == null) result = Result(draftId, cameraId, images, ok, cursor)
    }

    // Nothing was launched. The caller owns cleanup and the editor should offer a retry.
    fun launchFailed() {
        if (waiting && result == null) result = Result(draftId, cameraId = null, images = null, ok = false, cursor = null)
    }

    fun consume() {
        saved.remove<String>("request")
        saved.remove<String>("draft")
        saved.remove<Int>("cursor")
        saved.remove<String>("chosenTime")
        result = null
    }
}

internal class PhotoPicker(val state: PhotoRequestState, val launch: suspend (PickerRequest) -> Unit)

/** Register outside the keyed navigation entry. The result can arrive before a restored draft loads. */
@Composable
internal fun rememberPhotoPicker(inputs: PhotoInputs, state: PhotoRequestState): PhotoPicker {
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia(minOf(PostPhotos.LIMIT, MediaStore.getPickImagesMaxLimit()))) {
        state.receive(images = it)
    }
    val single = rememberLauncherForActivityResult(PickVisualMedia()) { state.receive(images = listOfNotNull(it)) }
    val camera = rememberLauncherForActivityResult(TakePicture()) { state.receive(ok = it) }
    return PhotoPicker(state) { request ->
        val id = if (request.camera) UUID.randomUUID().toString() else null
        val uri = id?.let { withContext(NonCancellable) { inputs.cameraUri(it) } }
        var started = false
        try {
            currentCoroutineContext().ensureActive()
            state.start(request, id)
            when {
                id == null && request.room == 1 -> single.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                id == null -> picker.launch(PickVisualMediaRequest.Builder()
                    .setMediaType(PickVisualMedia.ImageOnly).setMaxItems(request.room).build())
                uri != null -> camera.launch(uri)
                else -> throw ActivityNotFoundException()
            }
            started = true
        } catch (_: ActivityNotFoundException) {
            state.launchFailed()
        } catch (_: SecurityException) {
            state.launchFailed()
        } finally {
            if (!started && id != null) inputs.discard(id)
        }
    }
}

@Composable
internal fun HandlePhotoResult(model: ComposerViewModel, state: ComposerState, picker: PhotoPicker, inputs: PhotoInputs) {
    val pending = state.picker
    val returned = picker.state.result
    LaunchedEffect(model, pending) {
        if (pending != null) {
            picker.launch(pending)
            model.pickerLaunched()
        }
    }
    LaunchedEffect(model, returned, state.loaded, state.closed, pending) {
        if (returned == null || pending != null || (!state.loaded && !state.closed)) return@LaunchedEffect
        picker.state.consume()
        val camera = returned.cameraId
        if (state.closed || !model.ownsPicker(returned.draftId)) {
            if (camera != null) inputs.discard(camera)
            return@LaunchedEffect
        }
        model.importPhotos(selected = returned.images?.size ?: 0, cursor = returned.cursor) { existing ->
            when {
                camera != null -> inputs.cameraResult(camera, returned.ok, existing)
                returned.images != null -> inputs.selection(returned.images, existing)
                else -> null
            }
        }
    }
}

@Composable
internal fun HomePostPhoto(
    post: PostMeta, modifier: Modifier, download: Boolean, load: suspend (Boolean) -> ImageBitmap?,
) {
    key(post.blobId, post.thumbnail, post.cover, post.images) {
        val image by produceState<ImageBitmap?>(null, download) {
            // Never delay an existing preview, and let a quick scroll cancel a pending download.
            if (value == null) value = load(false)
            // A cached body photo can stand in for a cover until it becomes available.
            if (download && (value == null || post.cover != null)) {
                delay(300)
                value = load(true) ?: value
            }
        }
        image?.let { Image(it, null, modifier.background(MaterialTheme.colorScheme.surface), contentScale = ContentScale.Crop) }
    }
}

@Composable
internal fun HomePhoto(load: suspend (DraftPhoto) -> ImageBitmap?, photo: DraftPhoto, modifier: Modifier) {
    key(load, photo.sha256) {
        val preview by produceState<OriginalImage>(OriginalImage.Loading) {
            value = load(photo)?.let { OriginalImage.Ready(it) } ?: OriginalImage.Unavailable
        }
        when (val image = preview) {
            OriginalImage.Loading -> Box(modifier)
            OriginalImage.Unavailable -> Unit
            is OriginalImage.Ready -> Image(image.bitmap, null, modifier, contentScale = ContentScale.Crop)
        }
    }
}

@Composable
internal fun LocalPhoto(inputs: PhotoInputs, photo: DraftPhoto, modifier: Modifier) {
    val bitmap by produceState<ImageBitmap?>(null, inputs, photo.sha256) {
        value = inputs.thumbnail(photo, 512)
    }
    val image = bitmap
    if (image != null) Image(image, null, modifier, contentScale = ContentScale.Crop)
    else Box(modifier, contentAlignment = Alignment.Center) {
        Icon(WpisnikIcons.Image, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
