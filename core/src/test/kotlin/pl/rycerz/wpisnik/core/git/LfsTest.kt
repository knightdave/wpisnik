package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.lib.FileMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LfsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun entry(path: String, bytes: ByteArray) = TreeEntry(path, Publishers.blobId(bytes), FileMode.REGULAR_FILE.bits)

    @Test fun onlyNewPhotosUseTheFilterGitWouldApplyAtThisTip() {
        val files = mapOf(
            ".gitattributes" to """
                [attr]large filter=lfs
                [attr]picture large
                [attr]off filter=lfs
                [attr]off
                *.off off
                *.jpg picture
                *.png filter=lfs
                *.png -filter
                *.gif filter=lfs
                *.jpeg filter=lfs
                /cover.avif filter=lfs
                "hero pic.webp" filter=lfs
                "woda \305\202.webp" filter=lfs
                \#map.bmp filter=lfs
                \!day.bmp filter=lfs
                photos/**/tile[0-9].bmp filter=lfs
                *.md filter=lfs
                ?.bin filter=lfs
                ??.data filter=lfs
                "*.jpg" -diff
                *.large filter=other large
                *.small large filter=other
                *.keep filter=lfs
                *.keep !large
                art/ filter=lfs
                album/** filter=lfs
                red[[:space:]]fox.raw2 filter=lfs
                item[!a-b].dat filter=lfs
                [z-a].tif filter=lfs
                [[:].tif filter=lfs
                [[:x]*[[:digit:]].heic filter=lfs
                *multi*part*.pic filter=lfs
                *a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a.scan filter=lfs
                icons/*.svg filter=lfs
                **/x.zero filter=lfs
                deep/**\/x.esc filter=lfs
                back\\/x.esc filter=lfs
                map\*.pdf filter=lfs
                *.raw filter=lfs
                *.raw filter=other bad/name
                *.raw filter=other builtin_fake
                !*.jpg -filter
                *.jpg
            """.trimIndent(),
            "media/.gitattributes" to "*.jpg !filter\r\n*.gif filter=other\n*.jpeg filter\n/odd large",
            "media/inner/.gitattributes" to "*.jpg large\nskip.jpg -large",
        ).mapValues { it.value.encodeToByteArray() }
        val tree = files.mapValues { (path, bytes) -> entry(path, bytes) }
        val photos = linkedSetOf(
            "cover.avif", "other/cover.avif", "hero pic.webp", "woda ł.webp", "#map.bmp", "!day.bmp",
            "x.jpg", "x.JPG", "img.png", "media/a.jpg", "media/b.gif", "media/x.jpeg", "media/odd",
            "media/inner/skip.jpg", "media/inner/new/a.jpg", "original.raw",
            "a.bin", "ł.bin", "ł.data", "x.large", "x.small", "x.keep", "art/foo.txt",
            "z.tif", "a.tif", "[.tif", ":.tif", "xmas1.heic", "xmasA.heic",
            "a.off", "album/photo", "album/first/second/photo", "red fox.raw2", "redXfox.raw2",
            "a".repeat(36) + ".scan", "a".repeat(36) + ".other",
            "itema.dat", "itemc.dat", "a-multi-b-part-c.pic",
            "x/icons/a.svg", "icons/a.svg", "x.zero", "deep/x.esc", "deep/a/b/x.esc", "back/x.esc", "back\\/x.esc", "map*.pdf", "mapa.pdf",
            "photos/tile1.bmp", "photos/a/b/tile2.bmp", "photos/tiler.bmp", "absent/photo",
        )
        val repo = tmp.root
        GitProcess.run(repo, "init", "-q")
        for ((path, bytes) in files) repo.resolve(path).apply { parentFile.mkdirs() }.writeBytes(bytes)
        GitProcess.run(repo, "add", "--", *files.keys.toTypedArray())
        val paths = photos + "post.md"
        val output = GitProcess.run(repo, "check-attr", "--cached", "-z", "filter", "--stdin",
            stdin = paths.joinToString("\u0000", postfix = "\u0000").encodeToByteArray())
        val results = output.decodeToString().split('\u0000').dropLast(1).chunked(3)
        assertEquals(paths.toList(), results.map { it.first() })
        val tracked = results.filter { it.last() == "lfs" }.map { it.first() }.toSet()
        assertTrue("post.md" in tracked)
        val reads = mutableListOf<String>()
        val actual = lfsPhotos(photos, tree) { file, limit ->
            reads.add(file.path)
            files.getValue(file.path).also { assertTrue(it.size <= limit) }
        }
        assertEquals(tracked - "post.md", actual)
        assertEquals(files.keys.toList(), reads)
    }

    @Test fun aFullPostFitsASiteThatTracksEveryFileByItsPath() {
        val photos = (1..100).map { "public/media/aa/bb/cc/" + it.toString().padStart(64, '0') + ".webp" }.toSet()
        for (folder in listOf("public/media/photos/", "public/**/", "**/", "*")) {
            val rules = ((1..4000).map { "${folder}holiday-$it-in-the-hills.webp" } + photos.first())
                .joinToString("\n") { "$it filter=lfs diff=lfs merge=lfs -text" }.encodeToByteArray()
            val tracked = lfsPhotos(photos, mapOf(".gitattributes" to entry(".gitattributes", rules))) { _, limit ->
                rules.also { assertTrue(it.size <= limit) }
            }
            assertEquals(folder, setOf(photos.first()), tracked)
        }
    }

    @Test fun missingRulesAreDifferentFromUnavailableOrUntrustedRules() {
        val path = "folder/.gitattributes"
        val bytes = "*.jpg filter=lfs".encodeToByteArray()
        val regular = entry(path, bytes)
        val photos = setOf("folder/a.jpg")
        assertTrue(lfsPhotos(photos, emptyMap()) { _, _ -> error("absent") }.isEmpty())
        fun blocked(file: TreeEntry, read: (Int) -> ByteArray?) {
            assertThrows(InvalidAttributes::class.java) {
                lfsPhotos(photos, mapOf(path to file)) { _, limit -> read(limit) }
            }
        }
        val comment = byteArrayOf(35, -1, 10) + bytes + "\n# a\u0000b\n*.jpg -filter\n".encodeToByteArray()
        assertEquals(photos, lfsPhotos(photos, mapOf(path to entry(path, comment))) { _, _ -> comment })
        blocked(regular) { null }
        assertThrows(InvalidAttributes::class.java) {
            lfsPhotos(setOf("p/".repeat(65) + "a.jpg"), emptyMap()) { _, _ -> error("too deep") }
        }
        // Individually small rules can still exceed the work budget across a batch.
        val rules = ("*" + "z".repeat(500) + "* filter=lfs\n").repeat(40).encodeToByteArray()
        val longNames = (0..9).map { "a".repeat(128) + it + ".jpg" }.toSet()
        assertThrows(InvalidAttributes::class.java) {
            lfsPhotos(longNames, mapOf(".gitattributes" to entry(".gitattributes", rules))) { _, _ -> rules }
        }
        blocked(regular) { "wrong".encodeToByteArray() }
        blocked(regular.copy(mode = FileMode.SYMLINK.bits)) { error("link") }
        val large = ByteArray(1024 * 1024 + 1)
        blocked(entry(path, large)) {
            assertTrue(it < large.size)
            large
        }
    }

    @Test fun aBinaryPhotoGetsOneCanonicalPointerAndCopiesKeepTheirBytes() {
        val photo = ByteArray(256) { it.toByte() }
        val oid = "40aff2e9d2d8922e47afd4648e6967497158785fbd1da870e7110266bf944880"
        val expected = "version https://git-lfs.github.com/spec/v1\noid sha256:$oid\nsize 256\n"
        val pointer = checkNotNull(LfsPointer.forUpload(photo))
        assertEquals(oid, pointer.oid)
        assertEquals(256L, pointer.size)
        assertEquals(expected, pointer.bytes().decodeToString())
        assertEquals("d256b706895c0ef9ca6db4006b3d7ca006dec70d", Publishers.blobId(pointer.bytes()))
        assertNull(LfsPointer.forUpload(byteArrayOf()))
        for (text in listOf(expected, expected.trimEnd(), expected.replace("\n", "\r\n"),
            " \n$expected\n", expected.replace("\noid", "\n\noid"),
            expected.replace("git-lfs.", "hawser."),
            expected.replace("\noid", "\next-0-media sha256:$oid\noid"))) {
            assertEquals(pointer, LfsPointer.parse(text.encodeToByteArray()))
            assertNull(LfsPointer.forUpload(text.encodeToByteArray()))
        }
        for (text in listOf(expected.replace(oid, oid.uppercase()),
            expected.replace("256\n", "-1\n"), expected + "size 12\n", expected.replace("oid ", "oi\rd "),
            expected.replace("oid ", "oid  "), expected.replace(oid, "x"), "x".repeat(1024))) {
            assertNull(LfsPointer.parse(text.encodeToByteArray()))
            assertNotNull(LfsPointer.forUpload(text.encodeToByteArray()))
        }
    }
}
