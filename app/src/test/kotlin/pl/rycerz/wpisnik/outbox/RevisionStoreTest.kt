package pl.rycerz.wpisnik.outbox

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.workedExample

class RevisionStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir by lazy { temp.newFolder("revisions").toPath() }
    private fun store(files: OutboxFiles = DiskFiles) = RevisionStore(dir, files)
    private val target = Destination("git@example.org:site.git", "trunk")
    private val raw = "\uFEFF---\r\ntitle: Fog\r\n---\r\n\r\nPier.\r\n\r\n![A](/media/img.webp)".encodeToByteArray()
    private val post = TreeEntry("src/content/post/fog.md", Publishers.blobId(raw), 0x81ed)
    private val image = TreeEntry("public/media/img.webp", "a".repeat(40), 0x81a4)
    private val other = image.copy(path = "elsewhere.jpg")
    private val tree = listOf(post, image, other)
    private fun save(store: RevisionStore = store()) = store.capture(target, workedExample, post, raw, tree)

    @Test fun openingKeepsAnExactPrivateBaseWithoutFetchingAnImageOrCreatingADraft() {
        val key = requireNotNull(save())
        assertEquals(key, save())
        assertEquals(1, dir.toFile().list()!!.size)
        val opened = requireNotNull(store().open(key))
        assertEquals(target, opened.destination)
        assertEquals(post, opened.post.entry)
        assertEquals(listOf(image), opened.images)
        assertEquals("A", opened.post.initial.strip.single().description)
        assertEquals("Fog", opened.post.initial.draft.title)
        assertNull(opened.post.render(opened.post.initial))
        assertNotEquals(key, requireNotNull(store().capture(target.copy(branch = "next"), workedExample, post, raw, tree)))
        assertNotEquals(key, requireNotNull(store().capture(target, workedExample, post, raw,
            listOf(post, image.copy(blobId = "b".repeat(40))))))
    }

    @Test fun noSaveOnWrongSourceMissingDestinationOrAnIncompleteWrite() {
        assertNull(store().capture(target, workedExample, post, byteArrayOf(1), tree))
        assertNull(store().capture(target, workedExample, post, raw, listOf(image)))
        assertNull(store().capture(target, workedExample, post, raw, tree + post))
        assertNull(store().capture(target.copy(branch = ""), workedExample, post, raw, tree))
        assertNull(save(store(object : OutboxFiles by DiskFiles {
            override fun write(file: File, bytes: ByteArray) = false
        })))
        assertNull(save(store(object : OutboxFiles by DiskFiles {
            override fun sync(dir: File) = false
        })))
    }

    @Test fun onlyMatchingRegularImageIdentitiesCanBeUsed() {
        for (images in listOf(emptyList(), listOf(image.copy(mode = 0xa000)), listOf(image.copy(mode = 0xe000)))) {
            val key = requireNotNull(store().capture(target, workedExample, post, raw, listOf(post) + images))
            assertTrue(store().open(key)!!.images.isEmpty())
        }
    }

    @Test fun recaptureRepairsOnlyTheMatchingRegularFileAndNeverFollowsALink() {
        val key = requireNotNull(save())
        val path = dir.resolve(key)
        val other = temp.newFile("outside").toPath()
        Files.copy(path, other, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        Files.write(path, "damaged".encodeToByteArray())
        assertNull(store().open(key))
        assertNull(save(store(object : OutboxFiles by DiskFiles {
            override fun write(file: File, bytes: ByteArray) = false
        })))
        assertEquals("damaged", Files.readString(path))
        assertEquals(key, save())
        assertArrayEquals(Files.readAllBytes(other), Files.readAllBytes(path))
        assertEquals(post, store().open(key)!!.post.entry)
        Files.delete(path)
        Files.createSymbolicLink(path, other)
        assertNull(store().open(key))
        assertNull(save())
        assertTrue(Files.isSymbolicLink(path))
        assertNull(store().open("../outside"))
    }
}
