package pl.rycerz.wpisnik.outbox

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.photos.ImportedPhoto

class DraftPhotosTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir by lazy { tmp.newFolder("outbox") }
    private val input = ImportedPhoto(byteArrayOf(1, 2, 3), "webp")
    private fun open(files: OutboxFiles = DiskFiles) = Outbox(dir, { 0L }, { "1".repeat(16) }, files)
    private fun draft(vararg photos: DraftPhoto) = PostDraft("Snow", "posts", photos = photos.toList())
    private fun file(photo: DraftPhoto) = File(dir, "photos/" + photo.sha256)

    @Test fun oneImmutableCopySurvivesAColdOpenAndRemovalUntilNextStart() {
        val box = open()
        val photo = box.photos.save(input)!!
        assertEquals(photo, box.photos.save(input))
        val id = box.saveDraft(null, draft(photo))!!
        val again = open()
        assertEquals(draft(photo), again.items.value.single().draft)
        assertArrayEquals(input.bytes, again.photos.read(photo))
        assertEquals(id, again.saveDraft(id, draft()))
        assertArrayEquals(input.bytes, again.photos.read(photo))
        assertNull(open().photos.read(photo))
        assertFalse(file(photo).exists())
    }

    @Test fun undoOfAReadablePhotoStillLetsTheWriterSaveWithAnotherFileMissing() {
        val box = open()
        val absent = box.photos.save(input)!!
        val good = box.photos.save(ImportedPhoto(byteArrayOf(4, 5), "webp"))!!
        val id = box.saveDraft(null, draft(absent, good))!!
        assertTrue(file(absent).delete())
        assertEquals(id, box.saveDraft(id, draft(absent)))
        val restored = draft(absent, good).copy(text = "Keep this change too")
        assertEquals(id, box.saveDraft(id, restored))
        assertEquals(restored, open().items.value.single().draft)
        assertArrayEquals(byteArrayOf(4, 5), open().photos.read(good))
        assertNull(box.saveDraft(id, draft(absent, absent, good)))
        assertFalse(box.photos.fits(restored.photos))
    }

    @Test fun aMissingFileCannotPreventFurtherWritingOrAdmitANewMissingFile() {
        val box = open()
        val photo = box.photos.save(input)!!
        val id = box.saveDraft(null, draft(photo))!!
        assertTrue(file(photo).delete())
        val restored = open()
        val text = draft(photo).copy(text = "Keep these words")
        assertEquals(id, restored.saveDraft(id, text))
        assertEquals(text, open().items.value.single().draft)
        assertNull(restored.saveDraft(id, draft(photo, photo)))
        assertNull(restored.saveDraft(id, draft(photo.copy(sha256 = "0".repeat(64)))))
        assertEquals(id, restored.saveDraft(id, draft()))
        assertNull(restored.saveDraft(id, text))
    }

    @Test fun noPruningWithUnreadableRecordsOrWhenRetryingAnIncompleteOpen() {
        val box = open()
        val photo = box.photos.save(input)!!
        val broken = File(dir, "corrupt.json").apply { writeText("{") }
        assertArrayEquals(input.bytes, open().photos.read(photo))
        assertTrue(broken.delete())
        var refused = true
        val delayed = open(object : OutboxFiles by DiskFiles {
            override fun list(dir: Path): List<Path> {
                if (refused) throw IOException()
                return DiskFiles.list(dir)
            }
        })
        refused = false
        assertNotNull(delayed.saveDraft(null, draft()))
        assertArrayEquals(input.bytes, delayed.photos.read(photo))
        assertNull(open().photos.read(photo))
    }

    @Test fun missingOversizedOrCorruptContentCannotReplaceTheLastGoodDraft() {
        val box = open()
        val photo = box.photos.save(input)!!
        val id = box.saveDraft(null, draft())!!
        assertNull(box.saveDraft(id, draft(photo.copy(sha256 = "0".repeat(64)))))
        assertNull(box.saveDraft(id, draft(photo.copy(sha256 = "../outside"))))
        assertNull(box.saveDraft(id, draft(*Array(PostPhotos.LIMIT + 1) { photo })))
        val max = ImportedPhoto(ByteArray(8 shl 20), "gif")
        val large = box.photos.save(max)!!
        assertTrue(box.photos.fits(List(8) { large }))
        assertNull(box.saveDraft(id, draft(*Array(8) { large }, photo)))
        assertNull(box.photos.save(ImportedPhoto(ByteArray((8 shl 20) + 1), "webp")))
        file(photo).writeBytes(byteArrayOf(3, 2, 1))
        assertNull(box.photos.read(photo))
        assertNull(box.photos.save(input))
        assertNull(box.photos.restore(photo, byteArrayOf(4)))
        assertArrayEquals(byteArrayOf(3, 2, 1), file(photo).readBytes())
        assertEquals(photo, box.photos.restore(photo, input.bytes))
        assertArrayEquals(input.bytes, box.photos.read(photo))
        assertEquals(draft(), box.items.value.single().draft)
    }

    @Test fun aLinkCannotSupplyOrRedirectAPhoto() {
        val box = open()
        val outside = tmp.newFile().apply { writeBytes(input.bytes) }
        val photo = DraftPhoto(input.sha256, input.extension)
        val link = file(photo)
        link.parentFile!!.mkdirs()
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertNull(box.photos.read(photo))
        assertNull(box.photos.save(input))
        assertNull(box.photos.restore(photo, input.bytes))
        assertNull(box.saveDraft(null, draft(photo)))
        Files.delete(link.toPath())
        Files.delete(link.parentFile!!.toPath())
        Files.createSymbolicLink(link.parentFile!!.toPath(), tmp.root.toPath())
        assertNull(box.photos.save(input))
        assertFalse(File(tmp.root, photo.sha256).exists())
    }
}
