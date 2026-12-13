package pl.rycerz.wpisnik.photos

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.workedExample

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IncomingShareTest {
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val box get() = app.container.outbox
    private val one = Uri.parse("content://pictures/1")
    private val two = Uri.parse("content://pictures/2")

    private fun image(uri: Uri = one) = Intent(Intent.ACTION_SEND)
        .setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun many(vararg uris: Uri) = Intent(Intent.ACTION_SEND_MULTIPLE)
        .setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(*uris))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private suspend fun save(intent: Intent, grant: (Uri) -> Boolean = { true }) =
        app.container.saveSharedDraft(intent, grant)

    private fun picture(uri: Uri, colour: Int) {
        val bytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply {
                eraseColor(colour)
                compress(Bitmap.CompressFormat.JPEG, 92, it)
                recycle()
            }
        }.toByteArray()
        shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())
    }

    @Test fun refusedSharesSayWhyAndSaveNoPartialDraft() = runBlocking {
        val reasons = mutableListOf<ShareProblem>()
        suspend fun refuse(intent: Intent, grant: Boolean) {
            assertNull(app.container.saveSharedDraft(intent, { grant }, { reasons.add(it) }))
            assertTrue(box.items.value.isEmpty())
        }
        refuse(image(), false)
        refuse(many(*Array(11) { one }), true)
        picture(one, 0xff438268.toInt())
        shadowOf(app.contentResolver).registerInputStream(two, byteArrayOf(0).inputStream())
        refuse(many(one, two), true)
        assertEquals(listOf(ShareProblem.Access, ShareProblem.Count, ShareProblem.Photo), reasons)
    }

    @Test fun textStaysLiteralInItsOwnUnfinishedPostUntilSetup() = runBlocking {
        val text = " A harbour\n#sea"
        assertNotNull(save(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)))
        val item = box.items.value.single()
        assertEquals(OutboxState.Unfinished, item.state)
        assertEquals(text, item.draft.text)
        assertTrue(item.draft.awaitingSetup)
        assertFalse(box.hasWaiting())
    }

    @Test fun aTextShareDoesNotImportOrOpenTheLinkPreview() = runBlocking {
        val url = "https://example.org/harbour"
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                clipData = ClipData.newRawUri("preview", one)
            }
        assertNotNull(save(share) { fail("Unexpected grant lookup for a preview"); false })
        val draft = box.items.value.single().draft
        assertEquals(url, draft.text)
        assertTrue(draft.photos.isEmpty())
    }

    @Test fun theClipAndStreamCanNameTheSamePictureWithoutDuplicatingIt() = runBlocking {
        assertTrue(app.container.siteStore.save(Site("git@git.example.org:ola/blog.git", "main", workedExample)))
        picture(one, 0xff438268.toInt())
        val share = image().putExtra(Intent.EXTRA_TEXT, "Harbour").apply {
            clipData = ClipData.newRawUri("picture", one)
        }
        assertNotNull(save(share))
        val draft = box.items.value.single().draft
        assertEquals("Harbour", draft.text)
        assertEquals(workedExample.defaultFolder, draft.folder)
        assertEquals("en", draft.language)
        assertFalse(draft.awaitingSetup)
        assertEquals("webp", draft.photos.single().extension)
        assertNotNull(box.photos.read(draft.photos.single()))
    }

    @Test fun twoGrantedPhotosAreCopiedNowWithTheCaptionAndInOrder() = runBlocking {
        picture(one, 0xff438268.toInt())
        picture(two, 0xff2054da.toInt())
        val seen = mutableListOf<Uri>()
        assertNotNull(save(many(one, two).putExtra(Intent.EXTRA_TEXT, "Two")) { seen.add(it) })
        assertEquals(listOf(one, two), seen)
        val draft = box.items.value.single().draft
        assertEquals("Two", draft.text)
        assertEquals(2, draft.photos.distinct().size)
        assertTrue(draft.photos.all { box.photos.read(it) != null })
    }

    @Test fun captionsForMultiplePhotosStayInOrderInOneDraft() = runBlocking {
        picture(one, 0xff438268.toInt())
        picture(two, 0xff2054da.toInt())
        val share = many(one, two).putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, arrayListOf("Bay", "Ferry"))
        assertNotNull(save(share))
        val draft = box.items.value.single().draft
        assertEquals("Bay\nFerry", draft.text)
        assertEquals(2, draft.photos.size)
    }

    @Test fun aClipWithTwoPhotosKeepsBothCaptions() = runBlocking {
        picture(one, 0xff438268.toInt())
        picture(two, 0xff2054da.toInt())
        val share = many(one, two).apply {
            clipData = ClipData("pictures", arrayOf("image/jpeg"), ClipData.Item("Bay", null, one)).apply {
                addItem(ClipData.Item("Ferry", null, two))
            }
        }
        assertNotNull(save(share))
        assertEquals("Bay\nFerry", box.items.value.single().draft.text)
    }

    @Test fun differentNumbersOfImagesAndCaptionsDoNotMakeAPartialDraft() = runBlocking {
        val share = many(one, two).putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, arrayListOf("Bay"))
        assertNull(save(share) { fail("Unexpected grant lookup"); false })
        assertTrue(box.items.value.isEmpty())
    }

    @Test fun clipOnlyStreamsAlsoNeedTheGrant() = runBlocking {
        picture(one, 0xff438268.toInt())
        val share = Intent(Intent.ACTION_SEND).setType("image/png")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("photo", one) }
        assertNull(save(share) { false })
        assertNotNull(save(share))
        assertEquals(1, box.items.value.single().draft.photos.size)
    }

    @Test fun invalidGroupsAndMissingGrantsMakeNoDraftOrPartialCaption() = runBlocking {
        val invalid = listOf(
            image().setFlags(0),
            image(Uri.parse("file:///image.jpg")),
            image(Uri.parse("content://0@pictures/item")),
            image(Uri.parse("content://" + app.packageName + ".camera/file")),
            image().setType("text/plain"),
            image().putExtra(Intent.EXTRA_STREAM, "content://pictures/1"),
            image().apply { clipData = ClipData.newRawUri("other", two) },
            many(*Array(11) { one }),
            many(),
            Intent(Intent.ACTION_SEND).setType("image/*"),
            Intent(Intent.ACTION_SEND).setType("application/zip"),
        )
        for (intent in invalid) {
            assertNull(save(intent.putExtra(Intent.EXTRA_TEXT, "Caption")) { fail("Unexpected grant lookup"); false })
        }
        picture(one, 0xff438268.toInt())
        assertNull(save(many(one, two)) { it == one })
        shadowOf(app.contentResolver).registerInputStream(two, byteArrayOf(1, 2).inputStream())
        assertNull(save(many(one, two)))
        assertTrue(box.items.value.isEmpty())
    }

    @Test fun malformedOrEmptyTextCannotOpenAnEditor() = runBlocking {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
        assertNull(save(send))
        assertNull(save(send.putExtra(Intent.EXTRA_TEXT, "  ")))
        assertNull(save(send.putExtra(Intent.EXTRA_TEXT, 5)))
        assertNull(save(Intent(Intent.ACTION_MAIN).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Body")))
        assertTrue(box.items.value.isEmpty())
    }
}
