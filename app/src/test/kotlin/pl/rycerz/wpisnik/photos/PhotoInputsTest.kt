package pl.rycerz.wpisnik.photos

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.ui.composer.PhotoRequestState
import pl.rycerz.wpisnik.ui.composer.PickerRequest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoInputsTest {
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val id = UUID.randomUUID().toString()
    private val picture = ByteArrayOutputStream().also {
        Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xff438268.toInt())
            compress(Bitmap.CompressFormat.JPEG, 92, it)
            recycle()
        }
    }.toByteArray()
    private val inputs by lazy { app.container.photoInputs }
    private val raw get() = File(app.cacheDir, "captures/$id.jpg")

    @Before fun init() {
        assertFalse(raw.exists())
        // Android attaches this provider at process startup. Each test has a different cache root.
        val info = app.packageManager.resolveContentProvider(app.packageName + ".camera", 0)!!
        assertFalse(info.exported)
        assertTrue(info.grantUriPermissions)
        CameraProvider().attachInfo(app, info)
    }

    @Test fun pickerKeepsGoodPhotosOnBothSidesOfABadFileButSharesStayTogether() = runBlocking {
        val uris = (1..3).map { Uri.parse("content://pictures/$it") }
        fun supply() = uris.forEachIndexed { index, uri ->
            shadowOf(app.contentResolver).registerInputStream(uri,
                (if (index == 1) byteArrayOf(1, 2) else picture).inputStream())
        }
        supply()
        val picked = inputs.selection(uris, emptyList())
        assertEquals(2, picked.photos.size)
        assertEquals(mapOf(2 to PhotoFailure.Read), picked.skipped)
        supply()
        assertNull(inputs.picked(uris, emptyList()))
    }

    @Test fun thePhotoGroupIsRefusedTogetherWhenOnlyTheFirstFitsInTheRemainingBytes() = runBlocking {
        val files = app.container.outbox.photos
        val size = requireNotNull(PhotoImport.read { picture.inputStream() }).bytes.size
        val max = 8 shl 20
        val full = requireNotNull(files.save(ImportedPhoto(ByteArray(max), "gif")))
        val part = requireNotNull(files.save(ImportedPhoto(ByteArray(max - size), "gif")))
        val earlier = listOf(full, full, full, part)
        val one = Uri.parse("content://pictures/1")
        val two = Uri.parse("content://pictures/2")
        fun supply(uri: Uri) = shadowOf(app.contentResolver).registerInputStream(uri, picture.inputStream())
        supply(one)
        assertEquals(1, inputs.picked(listOf(one), earlier)?.size)
        supply(one)
        supply(two)
        assertNull(inputs.picked(listOf(one, two), earlier))
        supply(one)
        supply(two)
        val partial = inputs.selection(listOf(one, two), earlier)
        assertEquals(1, partial.photos.size)
        assertEquals(mapOf(2 to PhotoFailure.Total), partial.skipped)
    }

    @Test fun aFailedLaunchIsNotReportedAsACancelledCapture() {
        val saved = SavedStateHandle()
        val state = PhotoRequestState(saved)
        val request = PickerRequest("post", camera = true, room = 1)
        state.start(request, id)
        state.launchFailed()
        val error = requireNotNull(state.result)
        assertEquals("post", error.draftId)
        assertNull(error.cameraId)
        assertNull(error.images)
        state.consume()
        assertFalse(state.waiting)

        state.start(request, id)
        val restored = PhotoRequestState(SavedStateHandle(saved.keys().associateWith { saved.get<String>(it) }))
        restored.receive(ok = false)
        val cancellation = requireNotNull(restored.result)
        assertEquals("post", cancellation.draftId)
        assertEquals(id, cancellation.cameraId)
        assertFalse(cancellation.ok)
    }

    @Test fun onlyAnOpaqueIdAndAnIsolatedDestinationReachTheCamera() = runBlocking {
        assertNull(inputs.cameraUri("../example"))
        val uri = requireNotNull(inputs.cameraUri(id))
        assertEquals("content", uri.scheme)
        assertEquals(app.packageName + ".camera", uri.authority)
        assertTrue(raw.isFile)
        assertNull(inputs.cameraUri(id))
        assertFalse(inputs.accepts(uri))
        assertFalse(inputs.accepts(Uri.parse("content://0@" + uri.authority + "/photo")))
        assertFalse(inputs.accepts(Uri.fromFile(raw)))
        assertFalse(inputs.accepts(Uri.parse("https://example.org/a.jpg")))
        assertTrue(inputs.accepts(Uri.parse("content://media/1")))
    }

    @Test fun anExternalActivityMayOutliveTheOwnerButTheRawPhotoDoesNotSurviveImport() = runBlocking {
        assertNotNull(inputs.cameraUri(id))
        raw.writeBytes(picture)
        val restored = PhotoInputs(app, app.container.outbox.photos) { 1600 }
        val photo = restored.cameraResult(id, true, emptyList()).photos.single()
        assertFalse(raw.exists())
        assertEquals("webp", photo.extension)
        assertNotNull(app.container.outbox.photos.read(photo))
        assertEquals(PhotoFailure.Read, restored.cameraResult(id, true, emptyList()).skipped[1])
    }

    @Test fun deliveredThumbnailSurvivesRemovalOfTheFullDraftAndCanBeEvicted() = runBlocking {
        assertNotNull(inputs.cameraUri(id))
        raw.writeBytes(picture)
        val photo = inputs.cameraResult(id, true, emptyList()).photos.single()
        inputs.keepPreview(photo)
        app.container.outbox.photos.prune(emptySet())
        val reopened = PhotoInputs(app, app.container.outbox.photos) { 1600 }
        assertNull(reopened.thumbnail(photo, 512))
        assertEquals(32, reopened.homePreview(photo)?.width)
        val cached = File(app.cacheDir, "post-previews/" + photo.sha256)
        assertTrue(cached.delete())
        assertNull(reopened.homePreview(photo))
    }

    @Test fun postCardUsesTheFirstReadablePhotoAndKeepsOnlyItsSmallPreview() = runBlocking {
        val first = TreeEntry("media/a.jpg", "1".repeat(40), 0x81a4)
        val second = TreeEntry("media/b.jpg", "2".repeat(40), 0x81a4)
        val cover = TreeEntry("media/cover.jpg", "3".repeat(40), 0x81a4)
        val post = PostMeta("p/trip.md", "f".repeat(40), "Trip", "Trip.", null, null, emptyList(), 2, false,
            images = listOf(first, second))
        val reads = mutableListOf<TreeEntry>()
        fun read(image: TreeEntry): ByteArray {
            reads += image
            return if (image == first) byteArrayOf(0) else picture
        }
        assertEquals(32, inputs.postPreview(post, ::read) { it() }?.width)
        assertEquals(listOf(first, second), reads)
        val cached = File(app.cacheDir, "post-previews/" + second.blobId)
        assertTrue(cached.isFile)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val waiting = async {
            inputs.postPreview(post.copy(cover = cover), {
                started.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
                null
            }, download = true) { it() }
        }
        try {
            withTimeout(5_000) {
                started.await()
                assertNotNull(inputs.postPreview(post, { error("reread a known bad image or cached preview") }) { it() })
            }
        } finally {
            release.countDown()
        }
        assertNotNull(waiting.await())
        // A temporary miss must not suppress the next read.
        reads.clear()
        assertNotNull(inputs.postPreview(post.copy(cover = cover), ::read, download = true) { it() })
        assertEquals(listOf(cover), reads)
        val reopened = PhotoInputs(app, app.container.outbox.photos) { 1600 }
        assertEquals(32, reopened.postPreview(post.copy(images = listOf(second)), { error("reread") }) { it() }?.width)
        app.container.siteStore.clear()
        assertFalse(cached.exists())
    }

    @Test fun startingWithoutACachedListingRemovesOrphanedPreviewsOnly() {
        val previews = File(app.cacheDir, "post-previews").apply { mkdirs() }
        val unused = File(previews, "a".repeat(64)).apply { writeBytes(picture) }
        val other = File(previews, "other").apply { writeText("keep") }
        val link = File(previews, "b".repeat(64)).toPath()
        java.nio.file.Files.createSymbolicLink(link, other.toPath())
        pl.rycerz.wpisnik.AppContainer(app)
        assertFalse(unused.exists())
        assertEquals("keep", other.readText())
        assertTrue(java.nio.file.Files.isSymbolicLink(link))
    }

    @Test fun clearingTheSiteAlsoErasesTheDeliveredThumbnail() = runBlocking {
        assertNotNull(inputs.cameraUri(id))
        raw.writeBytes(picture)
        val photo = inputs.cameraResult(id, true, emptyList()).photos.single()
        inputs.keepPreview(photo)
        val cached = File(app.cacheDir, "post-previews/" + photo.sha256)
        assertTrue(cached.isFile)
        app.container.siteStore.clear()
        assertFalse(cached.exists())
        assertNotNull(app.container.outbox.photos.read(photo))
    }

    @Test fun cancelAndInvalidInputBothEraseTheOriginal() = runBlocking {
        assertNotNull(inputs.cameraUri(id))
        raw.writeBytes(picture)
        assertEquals(PhotoBatch(emptyList()), inputs.cameraResult(id, false, emptyList()))
        assertFalse(raw.exists())
        assertNotNull(inputs.cameraUri(id))
        raw.writeText("not a photo")
        assertEquals(PhotoFailure.Read, inputs.cameraResult(id, true, emptyList()).skipped[1])
        assertFalse(raw.exists())
    }

    @Test fun cleanupNeverFollowsLinksAndLeavesRecentCapturesAlone() = runBlocking {
        assertNotNull(inputs.cameraUri(id))
        val old = File(raw.parentFile, UUID.randomUUID().toString() + ".jpg").apply {
            writeBytes(picture)
            assertTrue(setLastModified(1L))
        }
        val other = File(raw.parentFile, "note").apply { writeText("keep") }
        val link = File(raw.parentFile, UUID.randomUUID().toString() + ".jpg").toPath()
        java.nio.file.Files.createSymbolicLink(link, other.toPath())
        inputs.sweep()
        assertTrue(java.nio.file.Files.isSymbolicLink(link))
        assertTrue(raw.exists())
        assertTrue(other.exists())
        assertFalse(old.exists())
    }
}
