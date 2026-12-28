package pl.rycerz.wpisnik.core.post

import org.eclipse.jgit.lib.FileMode
import org.junit.Assert.*
import org.junit.Test
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile

class OpenedPostTest {
    private val folder = Folder("posts", true, "yaml", listOf(
        Field("title", "title", "plain"), Field("description", "description", "plain"),
        Field("tags", "tags", "inline plain"),
    ), "{slug}.md", false, 60, DraftRule("draft", "true", "false"), "language", listOf("pl", "en"), true)
    private val profile = SiteProfile("plain", listOf(folder), "posts",
        MediaRule("public/media", "/media", "sha256-sharded"), null, null)
    private val beside = profile.copy(media = MediaRule("", "", "beside-post"))
    private val numbered = profile.copy(media = MediaRule("images", "/images", "slug-n"))
    private val hash = "aabbcc" + "0".repeat(58)
    private val photo = DraftPhoto(hash, "webp", "Shore")
    private val file = "posts/bay.md"
    private val header = "---\ntitle: Bay # note\nlang: pl\ndraft: false\ntags: [Bay, BAY, pl]\n---\n"
    private fun fixture(name: String) = javaClass.getResource("/fixtures/frontmatter/$name.md")!!.readText()
    private fun open(text: String, path: String = file, site: SiteProfile = profile,
        mode: Int = FileMode.REGULAR_FILE.bits): OpenedPost {
        val bytes = text.encodeToByteArray()
        return OpenedPost.open(site, TreeEntry(path, Publishers.blobId(bytes), mode), bytes)
    }
    private fun OpenedPost.update(draft: PostDraft) = requireNotNull(render(initial.copy(draft = draft)))
    private fun OpenedPost.replace(before: String, after: String): String {
        val draft = initial.draft
        return update(draft.copy(text = draft.text.replace(before, after))).bytes.decodeToString()
    }

    @Test fun openingAlwaysChecksSourceAndDestination() {
        val text = "Hello"
        val bytes = text.encodeToByteArray()
        val entry = TreeEntry(file, Publishers.blobId(bytes), FileMode.REGULAR_FILE.bits)
        assertThrows(IllegalArgumentException::class.java) { OpenedPost.open(profile, entry, byteArrayOf(0)) }
        val invalid = byteArrayOf(0x80.toByte())
        assertThrows(IllegalArgumentException::class.java) {
            OpenedPost.open(profile, entry.copy(blobId = Publishers.blobId(invalid)), invalid)
        }
        for (mode in listOf(FileMode.SYMLINK, FileMode.GITLINK, FileMode.TREE)) {
            assertThrows(IllegalArgumentException::class.java) { open(text, mode = mode.bits) }
        }
        for (bad in listOf("posts/../index.md", "other/post.md", "posts/_index.md", "posts/file.txt")) {
            assertThrows(IllegalArgumentException::class.java) { open(text, bad) }
        }
        val source = OpenedPost.open(profile, entry, bytes)
        bytes.fill(0)
        assertEquals(text, source.initial.draft.text)
        assertNull(source.render(source.initial))
    }

    @Test fun untouchedSourcesNeverProduceAnUpdate() {
        for (name in listOf("hugo-toml", "hugo-yaml", "zola-taxonomies", "comment-and-map", "imported-note",
            "hugo-bundle-index", "handwritten-post", "no-front-matter", "jekyll-post", "date-long")) {
            val text = fixture(name)
            for (fileText in listOf(text, "\uFEFF" + text.replace("\n", "\r\n"), text.trimEnd())) {
                val opened = open(fileText)
                assertNull(name, opened.render(opened.initial))
            }
        }
    }

    @Test fun importedPhotoAndTagsOpenWithoutRewritingTheRestOfThePost() {
        val text = fixture("imported-note")
        val source = open(text)
        val draft = source.initial.draft
        assertEquals("pl", draft.language)
        assertTrue(draft.description!!.startsWith("Rano mgła"))
        assertTrue(draft.text.endsWith("#vanlife #microblog"))
        assertFalse(draft.text.contains("!["))
        assertFalse(draft.text.contains("[#"))
        assertEquals("Zatoka o poranku", source.initial.strip.single().description)
        assertTrue(source.photos.single().path.startsWith("public/media/e3/1f/26/"))
        // The folded description also contains this verb, but only the body begins a line with it.
        assertEquals(text.substringBefore("\n\n[#").replace("\nRozbiliśmy", "\nZatrzymaliśmy") + "\n",
            source.replace("Rozbiliśmy", "Zatrzymaliśmy"))
    }

    @Test fun doNotPutTheEditableTagParagraphInsideAnUnclosedBlock() {
        for (start in listOf("~~~", "```", "<pre>", "<!--", "<script>")) {
            val body = "Typo\n\n$start\ncode"
            val source = open(header + body)
            assertEquals(body, source.initial.draft.text)
            assertEquals(header + body.replace("Typo", "Typos"), source.replace("Typo", "Typos"))
            val edit = source.initial.draft.copy(text = "$body\n\n#lake")
            assertEquals(header + edit.text, source.update(edit).bytes.decodeToString())
        }
    }

    @Test fun openingABlockBeforeTheUnchangedTagLineDoesNotAddItToTheFile() {
        for (start in listOf("~~~", "```", "<pre>", "<!--", "<script>")) {
            for (end in listOf("", "\n", "\n\n")) {
                val source = open(header + "Body" + end)
                val code = "Body\n\n$start\ncode"
                assertEquals(header + code + end, source.replace("Body", code))
            }
        }
    }

    @Test fun neverGuessWhetherEditedTagsInAnOpenBlockAreLiteral() {
        val source = open(header + "Body")
        for (start in listOf("~~~", "```", "<pre>", "<!--", "<script>")) {
            for (line in listOf("#bay #lake", "#lake", "#lake\n#bay")) {
                val edit = source.initial.draft.copy(text = "Body\n\n$start\ncode\n\n$line")
                assertThrows(AmbiguousEditTags::class.java) { source.update(edit) }
            }
        }
    }

    @Test fun requireASeparateParagraphEvenWhenTheSourceAlreadyEndsInANewline() {
        for (end in listOf("", "\n", "\n\n")) {
            val source = open(header + "Body" + end)
            for (separator in listOf("code", "#lake", "  #lake", "#lake #bay")) {
                val text = "Body\n\n```\ncode\n$separator\n#bay"
                assertThrows(AmbiguousEditTags::class.java) {
                    source.update(source.initial.draft.copy(text = text))
                }
            }
        }
    }

    @Test fun allowANewlineAfterTheUnchangedGeneratedParagraphInAnOpenBlock() {
        for (end in listOf("", "\n", "\n\n")) {
            val source = open(header + "Body" + end)
            val text = "Body\n\n```\ncode\n\n#bay\n"
            val update = source.update(source.initial.draft.copy(text = text))
            assertEquals(header + "Body\n\n```\ncode" + end, update.bytes.decodeToString())
        }
    }

    @Test fun neverGuessWhetherAnUnterminatedDirectiveIsAnEditedTag() {
        val source = open(header + "Body")
        val text = "Body\n\n```\n#endif"
        assertThrows(AmbiguousEditTags::class.java) { source.update(source.initial.draft.copy(text = text)) }
        val closed = "$text\n```"
        val update = source.update(source.initial.draft.copy(text = closed))
        assertEquals(closed, FrontMatter.parse(update.bytes.decodeToString())!!.body)
    }

    @Test fun typingTheCurrentLanguageTagDoesNotDuplicateItsMarker() {
        for (tags in listOf("Bay, BAY, pl", "pl, Bay, BAY", "Bay, PL, BAY")) {
            val text = header.replace("Bay, BAY, pl", tags) + "Body"
            val source = open(text)
            val typed = source.initial.draft.text.replace("#bay", "#pl #bay")
            assertNull(source.render(source.initial.copy(draft = source.initial.draft.copy(text = typed))))
            val after = source.replace("#bay", "#bay #pl #lake")
            val result = FrontMatter.parse(after)!!.frontMatter.list("tags")!!
            assertEquals(1, result.count { it.equals("pl", ignoreCase = true) })
            assertTrue("lake" in result)
        }
    }

    @Test fun deletingWhitespaceBeforeATrailingPhotoKeepsItInTheStrip() {
        val raw = fixture("imported-note")
        val source = open(raw)
        val before = source.initial.draft
        val draft = before.copy(text = before.text.substringBefore("#vanlife").trimEnd() + "\n\n#vanlife #microblog")
        val result = source.update(draft).bytes.decodeToString()
        assertTrue(result.contains("przeganiał.\n\n![Zatoka"))
        assertEquals(source.photos, open(result).photos)
    }

    @Test fun newTagsKeepExistingSpellingAndDoNotDuplicateTheNewLanguage() {
        val raw = header.replace("Bay, BAY, pl", "Bay, 'two words', pl, BAY, en") + "Body"
        val source = open(raw)
        val withTag = source.replace("#bay", "#bay #lake")
        assertEquals(listOf("Bay", "two words", "pl", "BAY", "lake", "en"),
            FrontMatter.parse(withTag)!!.frontMatter.list("tags"))
        val changed = source.update(source.initial.draft.copy(language = "en"))
        assertEquals(listOf("Bay", "two words", "BAY", "en"),
            FrontMatter.parse(changed.bytes.decodeToString())!!.frontMatter.list("tags"))
    }

    @Test fun rebuildingARealPostTouchesOnlyTheRequestedFieldOrLine() {
        for ((name, word) in mapOf(
            "hugo-toml" to "crossing", "hugo-yaml" to "crossing", "zola-taxonomies" to "sleepers",
            "comment-and-map" to "Body", "imported-note" to "przeganiał", "hugo-bundle-index" to "deck.webp",
            "handwritten-post" to "clutch went", "no-front-matter" to "paragraph", "jekyll-post" to "path",
            "date-iso" to "Text", "date-long" to "Text", "date-plain" to "Text", "date-short" to "Text",
        )) {
            val original = fixture(name)
            for (raw in listOf(original, original.trimEnd('\n'),
                "\uFEFF" + original.removePrefix("\uFEFF").replace("\n", "\r\n"))) {
                val eol = if ("\r\n" in raw) "\r\n" else "\n"
                val base = if (name == "imported-note") raw.substringBefore(eol + eol + "[#") + eol else raw
                val source = open(raw)
                assertEquals(name, base.replace(word, "revised"), source.replace(word, "revised"))
                val title = source.initial.draft.title ?: continue
                assertEquals(name, base.replaceFirst(title, "Dawn"),
                    source.update(source.initial.draft.copy(title = "Dawn")).bytes.decodeToString())
            }
        }
    }

    @Test fun preserveCarriageReturnsAndUnchangedMixedLinesAcrossInsertionsAndDeletions() {
        val cr = "One\rTwo\rThree\r"
        assertEquals("One\rLake\rThree\r", open(cr).replace("Two", "Lake"))
        val mixed = header + "One\r\nTwo\nThree\rFour\r\nFive"
        val source = open(mixed)
        assertEquals(header + "One\r\nLake\r\nTwo\nThree\rFour\r\nFive", source.replace("Two", "Lake\nTwo"))
        assertEquals(header + "One\r\nThree\rFour\r\nFive", source.replace("Two\n", ""))
    }

    @Test fun addedPhotosUseTheShardedPathOnAnExistingPost() {
        val source = open(header + "Before\n")
        val result = source.update(source.initial.draft.copy(photos = listOf(photo)))
        assertEquals("public/media/aa/bb/cc/$hash.webp", result.photos.single().path)
        assertEquals(header + "Before\n\n![Shore](/media/aa/bb/cc/$hash.webp)\n", result.bytes.decodeToString())
    }

    @Test fun anEditRetainsModeAndIdentityWithMixedEndingsAndNoFinalNewline() {
        val raw = "\uFEFF" + header.replace("\n", "\r\n") + "\r\nOne  \nTwo\r\nThree\nFour"
        val source = open(raw, mode = FileMode.EXECUTABLE_FILE.bits)
        val draft = source.initial.draft
        assertFalse(draft.text.contains('\r'))
        val result = source.update(draft.copy(text = draft.text.replace("One", "First").replace("Three", "Third")))
        assertEquals(file, source.entry.path)
        assertEquals(FileMode.EXECUTABLE_FILE.bits, source.entry.mode)
        assertEquals(raw.replace("One", "First").replace("Three", "Third"), result.bytes.decodeToString())
        assertThrows(IllegalArgumentException::class.java) { source.update(draft.copy(folder = "elsewhere")) }
        assertThrows(IllegalArgumentException::class.java) { source.update(draft.copy(text = "bad\uD800")) }
    }

    @Test fun existingHashtagsAndUnrelatedLinksAreNeverConsumedAsTags() {
        for (text in listOf("A\n\n#literal", "[#bay](/tags/bay)", "A\n\n[#bay](https://elsewhere.test/tags/bay)",
            "A\n\n[#bay](/tags/cove)", "A\n\n[#bay](/tags/bay) and words", "A\n\n```\n[#bay](/tags/bay)\n```")) {
            val fileText = "---\ntitle: Bay\n---\n$text"
            val source = open(fileText)
            assertTrue(source.initial.draft.text.contains(text))
            assertEquals(fileText.replace("title: Bay", "title: Fog"),
                source.update(source.initial.draft.copy(title = "Fog")).bytes.decodeToString())
        }
        val raw = header + "One\n\n#literal"
        assertEquals(raw.replace("One", "Two"), open(raw).replace("One", "Two"))
    }

    @Test fun editingTheBodyDoesNotTouchMissingOrUnsupportedFields() {
        val raw = "---\ntags: [one, 'two words', ONE]\nextra:\n  ref: a\n---\nBody\n"
        val source = open(raw)
        assertNull(source.initial.draft.title)
        assertEquals(raw.replace("Body", "New"), source.replace("Body", "New"))
        val changed = source.replace("#one", "#two")
        assertTrue("two words" in changed)
        assertTrue("extra:\n  ref: a\n" in changed)
        assertFalse("title:" in changed)
    }

    @Test fun editKnownFieldsOnlyAndKeepNestedTomlAndComments() {
        val raw = fixture("zola-taxonomies")
        val source = open(raw)
        val newText = source.replace("#walks #railway", "#Łódź #Path #PATH")
        assertEquals(listOf("łódź", "path"), FrontMatter.parse(newText)!!.frontMatter.list("taxonomies.tags"))
        assertEquals(raw.substringBefore("tags ="), newText.substringBefore("tags ="))
        val body = header + "Note"
        val s = open(body)
        val draft = s.initial.draft
        val out = s.update(draft.copy(title = "Rain", language = "en", draft = true)).bytes.decodeToString()
        assertTrue(out.startsWith("---\ntitle: Rain # note\nlang: en\ndraft: true\n"))
        assertEquals(listOf("Bay", "BAY", "en"), FrontMatter.parse(out)!!.frontMatter.list("tags"))
    }

    @Test fun invalidHeadersAndMdxArePlainSource() {
        for (raw in listOf("Plain text", "---\ntitle: [\n---\n# Words\n\n#hash", "<Component />\n\n#tag")) {
            val s = open(raw, "posts/bay.mdx")
            assertFalse(s.hasHeader)
            assertEquals(raw, s.initial.draft.text)
            assertEquals("Before\n$raw", s.update(s.initial.draft.copy(text = "Before\n$raw")).bytes.decodeToString())
            assertThrows(IllegalArgumentException::class.java) { s.update(s.initial.draft.copy(title = "Added")) }
        }
        val valid = open(header + "<Photo id={2}/>", "posts/bay.mdx")
        assertTrue(valid.hasHeader)
        assertEquals("Bay", valid.initial.draft.title)
    }

    @Test fun linesInsideFencesAndUncertainBlocksStayInTheEditor() {
        val image = "![The deck](deck.webp)"
        for (block in listOf(
            "    $image", "~~~\n$image\n~~~", "> $image", "- $image", "text $image", "$image caption",
            "![External](https://other.invalid/deck.webp)", "![](/other/deck.webp)", "![alt](../deck.webp)",
            "![alt](%2e%2e/deck.webp)", "![alt](foo%2Fdeck.webp)", "![alt](deck.webp?x=1)",
            "![alt](deck.webp \"caption\")", "![**alt**](deck.webp)", "$image\n![](//host.invalid/x)",
            List(PostPhotos.LIMIT + 1) { image }.joinToString("\n")
        )) {
            val text = "---\ntitle: Ferry\n---\n\nBefore\n\n$block\n"
            val source = open(text, "posts/ferry/index.md", beside)
            assertTrue(block, source.initial.strip.isEmpty())
            assertEquals(block, text.replace("Before", "After"), source.replace("Before", "After"))
        }
    }

    @Test fun changingOneCaptionLeavesOtherImageLinesAndLineEndingsAlone() {
        val text = "---\ntitle: Mist\n---\n\nMist.\n\n![A \\[boat\\]](/images/mist-1.webp)\n" +
            "![Rock &amp; sand](/images/mist-2.webp)"
        val crlf = text.replace("\n", "\r\n")
        val source = open(crlf, site = numbered)
        val strip = source.initial.strip
        assertEquals(listOf("A [boat]", "Rock & sand"), strip.map { it.description })
        assertEquals(listOf("images/mist-1.webp", "images/mist-2.webp"), source.photos.map { it.path })
        val changed = source.initial.copy(strip = listOf(strip.first().copy(description = "New [deck]\n!"), strip.last()))
        val rendered = requireNotNull(source.render(changed))
        assertEquals(crlf.replace("A \\[boat\\]", "New \\[deck\\] \\!"), rendered.bytes.decodeToString())
        assertEquals(source.photos.map { it.path }.toSet(), rendered.retained)
        assertTrue(rendered.removed.isEmpty())
    }

    @Test fun placingAnOriginalImageMovesTheLineAndKeepsItsPath() {
        val text = "---\ntitle: Test\ntags: [snow]\n---\n\nOne\n\nTwo\n\n![A](./deck.webp)\n"
        val source = open(text, "posts/trip/index.md", beside)
        val initial = source.initial
        val moved = source.place(initial, 0, PictureSpot.Cursor(initial.draft.text.indexOf("Two")))
        assertTrue(moved.edit.strip.isEmpty())
        assertTrue(moved.edit.draft.text.substring(0, moved.cursor).endsWith("![A](./deck.webp)\n\n"))
        assertTrue(moved.edit.draft.text.endsWith("#snow"))
        val update = requireNotNull(source.render(moved.edit))
        assertEquals(text.replace("One\n\nTwo\n\n![A](./deck.webp)", "One\n\n![A](./deck.webp)\n\nTwo"),
            update.bytes.decodeToString())
        assertEquals(setOf("posts/trip/deck.webp"), update.retained)
        assertTrue(update.removed.isEmpty())
        assertEquals(update.retained, source.render(initial.copy(strip = emptyList()))!!.removed)
    }

    @Test fun picturesAboveTheClosingBlockMoveToTheStripAndBack() {
        val a = "![A \\[boat\\]](/images/mist-1.webp)"
        val b = "![B](/images/mist-2.webp)"
        val c = "![C](/images/mist-3.webp)"
        val text = "---\ntitle: Mist\n---\n\nOne\n\n$a\n![X](https://other.invalid/x.webp)\n\nTwo\n\n$b\n$a\n\nEnd\n\n$c\n"
        val source = open(text, site = numbered)
        assertEquals(listOf(3, 1, 2), source.photos.map { it.path.substringAfter("mist-").substringBefore('.').toInt() })
        assertEquals(listOf(StripPhoto(0, "C")), source.initial.strip)
        assertEquals(3, source.photoCount(source.initial))
        fun PostEdit.line(name: String) = PostPictures.groups(draft.text).flatMap { it.lines }.first { it.description == name }
        val taken = source.takeBack(source.initial, source.initial.line("B"))!!
        assertEquals(listOf(StripPhoto(0, "C"), StripPhoto(2, "B")), taken.strip)
        assertEquals(3, source.photoCount(taken))
        val update = requireNotNull(source.render(taken))
        assertEquals(text.replace("$b\n$a", a).replace(c, "$c\n$b"), update.bytes.decodeToString())
        assertEquals(3, update.retained.size)
        assertTrue(update.removed.isEmpty())
        val back = source.place(taken, 1, PictureSpot.Beside(taken.line("A [boat]").start, after = false)).edit
        assertEquals(text.replace("$a\n![X]", "$b\n$a\n![X]").replace("$b\n$a\n\nEnd", "$a\n\nEnd"),
            source.render(back)!!.bytes.decodeToString())
        assertNull(source.takeBack(source.initial, source.initial.line("X")))
        // The strip can hold a picture only once, though the text may show it again.
        val first = source.takeBack(source.initial, source.initial.line("A [boat]"))!!
        assertNull(source.takeBack(first, first.line("A [boat]")))
        val alone = open(text.substringBefore("\n\nEnd") + "\n\nEnd", site = numbered)
        val end = alone.takeBack(alone.initial, alone.initial.line("B"))!!
        assertEquals("${alone.initial.draft.text.replace("$b\n$a", a)}\n\n$b\n",
            FrontMatter.parse(alone.render(end)!!.bytes.decodeToString())!!.body)
    }

    @Test fun aNewPhotoTakenBackKeepsTheDescriptionOfItsLine() {
        val other = photo.copy(sha256 = "e".repeat(64))
        val source = open(header + "One\n\nTwo\n", site = numbered)
        val draft = source.initial.draft.copy(photos = listOf(photo, other))
        val placed = PostPhotos.place(numbered, draft, listOf(1, 0), PictureSpot.Gap(draft.text.indexOf("Two"))).draft
        assertTrue("One\n\n![Shore](/images/bay-1.webp)\n![Shore](/images/bay-2.webp)\n\nTwo" in placed.text)
        val line = PostPictures.groups(placed.text).single().lines.last()
        val described = PostPictures.describe(placed.text, line, "A ] pier")
        val edit = source.initial.copy(draft = placed.copy(text = described.text))
        val moved = PostPictures.groups(described.text).single().lines.last()
        val back = source.takeBack(edit, moved)!!.draft
        assertEquals(listOf(placed.photos[1], photo.copy(description = "A ] pier")), back.photos)
        assertFalse("bay-2" in back.text)
        val twice = described.text.replace("Two", described.text.substring(moved.start, moved.end) + "\n\nTwo")
        assertNull(source.takeBack(edit.copy(draft = placed.copy(text = twice)), moved))
    }

    @Test fun strippingOneOccurrenceDoesNotRemoveAnotherReference() {
        val text = "---\ntitle: Mist\n---\n\nInline ![A](/images/mist-1.webp).\n\n![B](/images/mist-1.webp)\n"
        val source = open(text, site = numbered)
        val rendered = source.render(source.initial.copy(strip = emptyList()))!!
        assertEquals(setOf("images/mist-1.webp"), rendered.retained)
        assertTrue(rendered.removed.isEmpty())
        assertTrue("Inline ![A]" in rendered.bytes.decodeToString())
    }

    @Test fun newPhotosUseTheOpenedPathAndRespectOldReservationsAndTheCombinedLimit() {
        val raw = fixture("hugo-bundle-index")
        val source = open(raw, "posts/ferry/index.md", beside)
        val draft = source.initial.draft
        val changed = source.update(draft.copy(title = "Rain", photos = listOf(photo)))
        assertEquals("posts/ferry/$hash.webp", changed.photos.single().path)
        assertEquals(setOf("posts/ferry/deck.webp"), changed.retained)
        assertTrue("![The deck](deck.webp)\n![Shore]($hash.webp)" in changed.bytes.decodeToString())
        assertThrows(IllegalArgumentException::class.java) {
            source.update(draft.copy(photos = List(PostPhotos.LIMIT) { photo }))
        }
        val ordered = open("---\ntitle: Bay\n---\n\n![Water](/images/bay-1.webp)\n", site = numbered)
        val added = ordered.update(ordered.initial.draft.copy(photos = listOf(photo)))
        assertEquals("images/bay-2.webp", added.photos.single().path)
    }

    @Test fun placingInsteadOfRemovingDoesNotMakeRoomForAnotherPhoto() {
        val source = open("---\ntitle: Mist\n---\n\nMist.\n\n![A](/images/mist-1.webp)\n", site = numbered)
        val moved = source.place(source.initial, 0, PictureSpot.Cursor(0)).edit
        assertThrows(IllegalArgumentException::class.java) {
            source.render(moved.copy(draft = moved.draft.copy(photos = List(PostPhotos.LIMIT) { photo })))
        }
        val count = moved.draft.copy(photos = List(PostPhotos.LIMIT - 1) { photo })
        assertEquals(PostPhotos.LIMIT - 1, source.render(moved.copy(draft = count))!!.photos.size)
        val without = moved.draft.copy(text = "Mist.", photos = List(PostPhotos.LIMIT) { photo })
        assertEquals(PostPhotos.LIMIT, source.render(moved.copy(draft = without))!!.photos.size)
    }

    @Test fun onlyDirectImporterLinksAreRemovedAndCodeRemainsLiteral() {
        val reference = header + "One\n\n[tag]: /tags/bay\n\n[#bay][tag]\n"
        assertEquals(reference.replace("One", "Two"), open(reference).replace("One", "Two"))
        val source = open(header + "One")
        val edited = "One\n\n~~~\n\n#bay"
        val bytes = source.update(source.initial.draft.copy(text = edited)).bytes
        assertEquals(header + "One\n\n~~~", bytes.decodeToString())
        // An identical literal inside a closed fence stays in the source.
        val closed = "$edited\n~~~"
        assertEquals(header + closed, source.replace("One", closed))
    }

    @Test fun whenARealTagLineBecomesProseKeepItInTheBody() {
        val source = open(header + "One")
        val edited = source.initial.draft.text + " by the lake."
        val text = source.update(source.initial.draft.copy(text = edited)).bytes.decodeToString()
        assertTrue(text.endsWith(edited))
        assertEquals(listOf("pl"), FrontMatter.parse(text)!!.frontMatter.list("tags"))
    }

    @Test fun addingTagsBeforeTheGeneratedLineNeverLeavesThemInTheBody() {
        for (body in listOf("", "One\n\n", "One\n", "One", "One\n\n\n")) {
            val source = open(header + body)
            val before = source.initial.draft
            val text = before.text.replace("#bay", "#lake #bay")
            val after = FrontMatter.parse(source.update(before.copy(text = text)).bytes.decodeToString())!!
            assertEquals(body, after.body)
            assertEquals(listOf("lake", "Bay", "BAY", "pl"), after.frontMatter.list("tags"))
        }
    }

    @Test fun aNewInlineReferenceReservesItsNumberAndRequiresARealFile() {
        val source = open("---\ntitle: Bay\n---\n\nMist.\n", site = numbered)
        val edit = source.initial.draft.copy(text = "Mist ![View](/images/bay-1.webp).", photos = listOf(photo))
        val updated = source.update(edit)
        assertEquals("images/bay-2.webp", updated.photos.single().path)
        assertEquals(setOf("images/bay-1.webp"), updated.retained)
        assertTrue(updated.removed.isEmpty())
    }

    @Test fun changingTagsAndProseTogetherPreservesTheOriginalBodyEnding() {
        for (ending in listOf("", "\n", "\n\n", "\n\n\n", "\r\n")) {
            val source = open(header + "One$ending")
            val before = source.initial.draft
            val edit = before.copy(text = before.text.replace("One", "Two").replace("#bay", "#lake"))
            val result = FrontMatter.parse(source.update(edit).bytes.decodeToString())!!
            assertEquals("Two$ending", result.body)
            assertEquals(listOf("lake", "pl"), result.frontMatter.list("tags"))
        }
    }

    @Test fun removingGeneratedTagsDoesNotConsumeAnOriginalHashtagParagraphAfterOtherEdits() {
        for (literal in listOf("#literal", "#bay", "#Bay #BAY")) {
            val source = open(header + "One\n\n$literal")
            val edit = source.initial.draft.copy(text = "Two\n\n$literal")
            val result = FrontMatter.parse(source.update(edit).bytes.decodeToString())!!
            assertEquals(edit.text, result.body)
            assertEquals(listOf("pl"), result.frontMatter.list("tags"))
        }
    }

    @Test fun anAbsentVisibilityKeyIsWrittenAsALiteralInBothFormats() {
        for (text in listOf("---\ntitle: Bay\n---\n\nText", "+++\ntitle = \"Bay\"\n+++\n\nText")) {
            val source = open(text)
            val update = source.update(source.initial.draft.copy(draft = true))
            val fm = FrontMatter.parse(update.bytes.decodeToString())!!.frontMatter
            assertEquals("true", fm.scalar("draft"))
            assertEquals("plain", fm.style("draft"))
        }
    }

    @Test fun aBlankTitleAndDescriptionRequestAutomaticValuesOnlyForThoseFields() {
        val raw = "---\ntitle: Old\ndescription: Short\n---\n\nAt the pier. Fog."
        val source = open(raw)
        val draft = source.initial.draft
        val title = source.update(draft.copy(title = null)).bytes.decodeToString()
        assertEquals(raw.replace("Old", "At the pier"), title)
        val description = source.update(draft.copy(description = "")).bytes.decodeToString()
        assertEquals(raw.replace("Short", "At the pier. Fog."), description)
    }
}
