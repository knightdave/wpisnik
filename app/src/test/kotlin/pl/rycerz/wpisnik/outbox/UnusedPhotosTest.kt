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
        val prose = mapOf(source.path to "*Dune*.[^1] See **Note**.[link](url)".encodeToByteArray())
        val deletable = unreferencedPhotos(scene, setOf(photo), prose, emptySet(), emptySet()) { _, _ ->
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

    @Test fun aLargePostCleansUpAfterItselfOnASiteWithMuchText() {
        val many = (1..50).map { TreeEntry("public/media/quiet-bay-$it.webp", it.toString().padStart(40, '0'), 0x81a4) }
        val text = "Words. ".repeat(110_000).encodeToByteArray()
        val pages = listOf("a.md", "b.md").map { TreeEntry("posts/$it", "f".repeat(40), 0x81a4) }
        val tree = (many + pages).associateBy { it.path }
        assertEquals(50, unreferencedPhotos(tree, many.toSet(), emptyMap(), emptySet(), emptySet()) { _, _ -> text }.size)
    }

    @Test fun keepReferencesOutsideMarkdownInTheNewSourceAndOtherQueuedFiles() {
        for (text in listOf(
            "---\ncover: /media/bay%20photo.webp\n---",
            "<img src='https://photos.example.org/media/bay%20photo.webp'>",
            "Some text mentioning bay photo.webp",
            "[bay]: /media/%62ay%20photo%2Ewebp",
            "![bay](./bay%20photo.webp)",
            "gallery: cover*.[jJ][pP][gG](large)",
            "**Note**.[a [b](c)",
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

    @Test fun aSiteLandingPageAndAnAncestorSectionDoNotOwnEveryPhoto() {
        for (page in listOf("index.md", "index.html", "public/_index.pl.md")) {
            val tree = scene + (page to source.copy(path = page))
            assertEquals(page, setOf(photo.path), unreferencedPhotos(tree, setOf(photo), updated, emptySet(), emptySet()) { _, _ ->
                "Welcome".encodeToByteArray()
            })
        }
        for (root in listOf("docs", "src", "site")) {
            val landing = source.copy(path = "$root/index.html")
            val image = photo.copy(path = "$root/media/cloud.jpg")
            val post = source.copy(path = "$root/posts/snow.md")
            val tree = listOf(landing, image, post).associateBy { it.path }
            fun unused(folders: List<String>, text: String = "Welcome") = unreferencedPhotos(
                tree, setOf(image), emptyMap(), setOf(post.path), emptySet(), folders,
            ) { _, _ -> text.encodeToByteArray() }
            assertEquals(root, setOf(image.path), unused(listOf("$root/posts")))
            assertTrue(unused(listOf("$root/posts"), "Cover: cloud.jpg").isEmpty())
            assertTrue(unused(listOf("${root}2/posts")).isEmpty())
            assertTrue(unused(listOf(root, "$root/posts")).isEmpty())
        }
        val own = scene + ("public/media/_index.md" to source.copy(path = "public/media/_index.md"))
        assertTrue(unreferencedPhotos(own, setOf(photo), updated, emptySet(), emptySet()) { _, _ -> byteArrayOf() }.isEmpty())
    }

    @Test fun aGalleryMayUseExternalPhotosByPatternOrByFolder() {
        val template = "layouts/gallery.html"
        val tree = scene + (template to source.copy(path = template))
        for (text in listOf("{{ readDir \"media\" }}", "{{ os.ReadDir \"public\" }}", "{{ resources.Match \"media/**\" }}",
            "{% for image in site.static_files %}", "gallery: *.jpg", "glob('public/media/*')", "os.readdir(path)",
            "files: '%2A.WEBP'", "gallery: *.{avif,png}", "pattern: 'media/*'", "glob (dir)", "files: 'media/**'",
            "glob.sync(pattern)", "photos: *.*", "gallery: *.jpeg", "files: 'public/media/*bay*'",
            "files: '*.[jp][pn]g'", "files: '*.@(jpg|png)'", "files: '*.jp[e]g'", "files: '*.j?g'",
            "'*.' + ext", "\"*.%s\" % ext", "'*.' . \$ext", "files: '*.[^x]pg'",
            "'cover*.' + ext", "\"IMG_*.\" + ext")) {
            assertTrue(text, unreferencedPhotos(tree, setOf(photo), updated, emptySet(), emptySet()) { _, _ ->
                text.encodeToByteArray()
            }.isEmpty())
        }
        for ((path, text) in listOf(
            "posts/story.md" to "A glob of **paint**. More *paint*. Another glob. \"*Dune*.\"",
            ".gitignore" to "*.log\nassets/**",
            "docs/.gitattributes" to "*.jpg filter=lfs",
            "theme.js" to "/*! licence */\n/** Scale */ const n = a*.5",
        )) {
            val proposed = updated + (path to text.encodeToByteArray())
            assertEquals(path, setOf(photo.path), unreferencedPhotos(scene, setOf(photo), proposed,
                emptySet(), emptySet()) { _, _ -> error("all text is local") })
        }
    }

    @Test fun implicitBundleArtworkSurvivesEditsButMayBeRemovedWithItsPage() {
        val cover = photo.copy(path = "bridge/cover.jpg")
        for (page in listOf("bridge/index.md", "bridge/index.pl.md", "bridge/_index.mdx")) {
            val tree = listOf(cover, source.copy(path = page)).associateBy { it.path }
            assertTrue(unreferencedPhotos(tree, setOf(cover), mapOf(page to "Bridge".encodeToByteArray()),
                emptySet(), emptySet()) { _, _ -> null }.isEmpty())
            assertEquals(setOf(cover.path), unreferencedPhotos(tree, setOf(cover), emptyMap(),
                setOf(page), emptySet()) { _, _ -> null })
        }
    }

    @Test fun referencesInSvgCssAndTemplatesDoNotDisambiguateBySourceFolder() {
        val first = photo.copy(path = "one/cover.jpg")
        val second = photo.copy(path = "two/cover.jpg")
        for ((path, text) in listOf(
            "two/icon.svg" to "<image href='../one/cover.jpg'/>",
            "two/theme.css" to "body { background:url(./cover.jpg) }",
            "two/layout.html" to "<img src='./cover.jpg'>",
            "two/layout.html" to "{{ .Resources.GetMatch \"*.jpg\" }}",
        )) {
            val tree = listOf(first, second, source.copy(path = path)).associateBy { it.path }
            assertTrue(path, unreferencedPhotos(tree, setOf(first), emptyMap(), emptySet(), emptySet()) { _, _ ->
                text.encodeToByteArray()
            }.isEmpty())
        }
    }

    @Test fun deletingOneBundleLeavesTheOtherCoverAndChecksItsPageForCrossReferences() {
        val first = photo.copy(path = "one/cover.jpg")
        val second = photo.copy(path = "two/cover.jpg")
        val one = source.copy(path = "one/index.md")
        val two = source.copy(path = "two/index.md")
        val tree = listOf(first, second, one, two).associateBy { it.path }
        fun check(link: String) = unreferencedPhotos(tree, setOf(first, second), emptyMap(), setOf(one.path), emptySet()) { entry, _ ->
            assertEquals(two, entry)
            "![]($link)".encodeToByteArray()
        }
        assertEquals(setOf(first.path), check("./cover.jpg"))
        assertTrue(check("../one/cover.jpg").isEmpty())
    }

    @Test fun explicitPathsInAnIndependentFolderDoNotClaimAnotherCover() {
        val first = photo.copy(path = "one/cover.jpg")
        val second = photo.copy(path = "two/cover.jpg")
        val text = source.copy(path = "two/post.md")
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
