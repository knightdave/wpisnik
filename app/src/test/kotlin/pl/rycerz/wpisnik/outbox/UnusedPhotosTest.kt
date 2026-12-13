package pl.rycerz.wpisnik.outbox

import org.junit.Assert.*
import org.junit.Test
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.TreeEntry

class UnusedPhotosTest {
    private val photo = TreeEntry("public/media/bay photo.webp", "a".repeat(40), 0x81a4)
    private val source = TreeEntry("posts/snow.md", "b".repeat(40), 0x81a4)
    private val scene = listOf(photo, source).associateBy { it.path }
    private val used = "![](/media/bay%20photo.webp)".encodeToByteArray()
    private val updated = mapOf(source.path to "New post".encodeToByteArray())

    @Test fun onlyOriginalRegularPhotosStillAtTheOpenedIdentityCanGo() {
        val deletable = unreferencedPhotos(scene, setOf(photo), updated, emptySet(), emptySet()) { _, _ ->
            error("a filtered photo and the superseded source need no read")
        }
        assertEquals(setOf(photo.path), deletable)
        assertEquals(deletable, unreferencedPhotos(scene, setOf(photo), emptyMap(), setOf(source.path), emptySet()) { _, _ ->
            error("a deleted source is not in the final tree")
        })
        for (different in listOf(photo.copy(mode = 0xa000), photo.copy(mode = 0x81ed), photo.copy(blobId = "d".repeat(40)))) {
            val changed = scene + (photo.path to different)
            assertTrue(unreferencedPhotos(changed, setOf(photo), updated, emptySet(), emptySet()) { _, _ -> null }.isEmpty())
        }
        assertTrue(unreferencedPhotos(scene, setOf(photo), updated, emptySet(), setOf(photo.path)) { _, _ -> null }.isEmpty())
        assertTrue(unreferencedPhotos(scene, setOf(photo), updated + (photo.path to used), emptySet(), emptySet()) { _, _ -> null }.isEmpty())
    }

    @Test fun keepReferencesOutsideMarkdownInTheNewSourceAndOtherQueuedFiles() {
        for (text in listOf(
            "---\ncover: /media/bay%20photo.webp\n---",
            "<img src='https://photos.example.org/media/bay%20photo.webp'>",
            "Some text mentioning bay photo.webp",
            "[bay]: /media/%62ay%20photo%2Ewebp",
            "![bay](./bay%20photo.webp)",
            "<image href='../media/bay%20photo.webp' />",
            "a { background: url(../media/bay%20photo.webp); }",
            "a { background: url(/media/bay%2520photo.webp); }",
        )) {
            val data = text.encodeToByteArray()
            for (writes in listOf(mapOf(source.path to data), updated + ("other/entry.mdx" to data))) {
                assertTrue(text, unreferencedPhotos(scene, setOf(photo), writes, emptySet(), emptySet()) { _, _ -> null }.isEmpty())
            }
        }
    }

    @Test fun svgAndUninspectableFilesPreventAnUnsafeRemoval() {
        val other = source.copy(path = "assets/elsewhere.svg")
        val tree = scene + (other.path to other)
        for (content in listOf(null, byteArrayOf(0), byteArrayOf(-1), used, "<image href='/media/bay%20photo.webp'/>".encodeToByteArray())) {
            assertTrue(unreferencedPhotos(tree, setOf(photo), updated, emptySet(), emptySet()) { _, _ -> content }.isEmpty())
        }
        assertTrue(unreferencedPhotos(tree, setOf(photo), updated, emptySet(), emptySet()) { _, _ ->
            throw GitError.NotLocal(other.path)
        }.isEmpty())
        assertTrue(unreferencedPhotos(tree + (other.path to other.copy(mode = 0xa000)), setOf(photo),
            updated, emptySet(), emptySet()) { _, _ -> byteArrayOf() }.isEmpty())
        assertEquals(setOf(photo.path), unreferencedPhotos(tree, setOf(photo), updated, emptySet(), emptySet()) { _, _ ->
            "<svg/>".encodeToByteArray()
        })
    }

    @Test fun explicitPathsInAnIndependentBundleDoNotClaimAnotherCover() {
        val first = photo.copy(path = "one/cover.jpg")
        val second = photo.copy(path = "two/cover.jpg")
        val text = source.copy(path = "two/index.md")
        val tree = listOf(first, second, text).associateBy { it.path }
        fun check(link: String) = unreferencedPhotos(tree, setOf(first, second), emptyMap(), emptySet(), emptySet()) { _, _ ->
            "![]($link)".encodeToByteArray()
        }
        assertEquals(setOf(first.path), check("./cover.jpg"))
        assertEquals(setOf(second.path), check("../one/cover.jpg"))
        assertTrue(check("cover.jpg").isEmpty())
        assertTrue(check("../absent/cover.jpg").isEmpty())
    }
}
