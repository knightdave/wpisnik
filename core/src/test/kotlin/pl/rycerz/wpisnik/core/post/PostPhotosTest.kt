package pl.rycerz.wpisnik.core.post

import java.time.OffsetDateTime
import kotlinx.serialization.json.Json
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Image
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.junit.Assert.*
import org.junit.Test
import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile

class PostPhotosTest {
    private val now = OffsetDateTime.parse("2026-04-04T12:00:00Z")
    private val folder = Folder("posts", true, "yaml", listOf(Field("tags", "tags", "inline plain")),
        "{slug}.md", false, null, null, null, emptyList(), false)
    private val hash = "aabbcc" + "0".repeat(58)
    private val a = DraftPhoto(hash, "webp", "View")
    private val b = DraftPhoto("d".repeat(64), "gif", "Moving")
    private val rule = MediaRule("public/media", "/media", "sha256-sharded")
    private val profile = SiteProfile("plain", listOf(folder), folder.path, rule, null, null)
    private val numbered = profile.copy(media = MediaRule("images", "/images", "slug-n"))
    private val base = PostDraft("Snow.\n\n#Ice #Cold", folder.path, photos = listOf(a))
    private fun prepared(draft: PostDraft, site: SiteProfile = profile, used: Set<String> = emptySet()) =
        PostFile.prepare(site, draft, now, used)

    private fun images(text: String): List<Image> = buildList {
        Parser.builder().build().parse(text).accept(object : AbstractVisitor() {
            override fun visit(image: Image) { add(image) }
        })
    }

    @Test fun oldDraftsNeedNoMigrationAndTextOnlyOutputDoesNotChange() {
        val old = """{"text":"Snow.","folder":"posts"}"""
        val draft = Json.decodeFromString<PostDraft>(old)
        assertTrue(draft.photos.isEmpty())
        assertEquals(old, Json.encodeToString(draft))
        val disk = Json { encodeDefaults = true }
        assertEquals("""{"text":"Snow.","folder":"posts","title":null,"description":null,"language":null,"draft":false}""",
            disk.encodeToString(draft))
        val plain = PostFile.render(folder, PostFile.newPost(folder, draft, now))
        val result = prepared(draft)
        assertEquals(plain.text, result.bytes.decodeToString())
        assertTrue(result.photos.isEmpty())
    }

    @Test fun hashLayoutAndTagsKeepOneImageParagraphWithLiteralDescriptions() {
        val alt = """A [pier](hidden) &amp; ![nested] <track> *x* \ ą 🛶""" + "\r\nnext"
        val draft = base.copy(photos = listOf(a.copy(description = alt), b))
        val result = prepared(draft)
        val file = requireNotNull(FrontMatter.parse(result.bytes.decodeToString()))
        assertEquals(listOf("ice", "cold"), file.frontMatter.list("tags"))
        val images = images(file.body)
        assertEquals(2, images.size)
        assertEquals("/media/aa/bb/cc/$hash.webp", images.first().destination)
        assertEquals("public/media/aa/bb/cc/$hash.webp", result.photos.first().path)
        assertEquals(hash, result.photos.first().sha256)
        assertEquals("/media/dd/dd/dd/${b.sha256}.gif", images.last().destination)
        val caption = images.first().firstChild as Text
        assertNull(caption.next)
        assertEquals(alt.replace("\r\n", " "), caption.literal)
        assertTrue(file.body.trimStart().startsWith("Snow.\n\n!["))
        assertTrue(file.body.endsWith(".webp)\n![Moving](/media/dd/dd/dd/${b.sha256}.gif)\n"))
    }

    @Test fun slugUsesBothRepoAndLocallyReservedNamesWithoutRenumberingPlacedPhotos() {
        val placed = PostPhotos.place(numbered, base, listOf(0), PictureSpot.Cursor(5), setOf("images/snow-1.webp"))
        assertEquals("Snow.\n\n![View](/images/snow-2.webp)\n\n#Ice #Cold", placed.draft.text)
        assertEquals(placed.draft.text.indexOf("#Ice"), placed.cursor)
        val edited = placed.draft.copy(text = placed.draft.text.replace("View", "New caption"), title = "Spring")
        assertEquals(edited, Json.decodeFromString<PostDraft>(Json.encodeToString(edited)))
        val changedSite = profile.copy(media = MediaRule("other", "/other", "slug-n"))
        val result = prepared(edited, changedSite)
        assertEquals("posts/spring.md", result.renderedPath)
        assertEquals("images/snow-2.webp", result.photos.single().path)
        assertTrue(result.bytes.decodeToString().contains("![New caption](/images/snow-2.webp)"))
        val empty = base.copy(text = "")
        val one = prepared(empty, numbered)
        val two = prepared(empty, numbered, one.photos.map { it.path }.toSet())
        assertEquals("images/post-1.webp", one.photos.single().path)
        assertEquals("images/post-2.webp", two.photos.single().path)
    }

    @Test fun samePublicPrefixWithANewMediaFolderCannotReuseAnInlineUrl() {
        val placed = PostPhotos.place(numbered, base, listOf(0), PictureSpot.Cursor(5)).draft
        val another = a.copy(sha256 = "e".repeat(64), description = "Another")
        val edited = placed.copy(photos = placed.photos + another)
        val moved = numbered.copy(media = numbered.media.copy(folder = "other"))
        val sent = prepared(edited, moved)
        assertEquals(listOf("images/snow-1.webp", "other/snow-2.webp"), sent.photos.map { it.path })
        val second = PostPhotos.place(moved, edited, listOf(1), PictureSpot.Cursor(0))
        assertTrue(second.draft.text.startsWith("![Another](/images/snow-2.webp)"))
        val bad = another.copy(placement = PhotoTarget(moved.media, "snow-1.webp"))
        assertFalse(PostFile.validate(moved, placed.copy(photos = placed.photos + bad), now).isEmpty())
    }

    @Test fun aDraftInTheOldFolderReservesItsPublicUrlForOtherDrafts() {
        val moved = numbered.copy(media = numbered.media.copy(folder = "other"))
        val original = PostPhotos.place(numbered, base, listOf(0), PictureSpot.Cursor(5)).draft
        val used = PostPhotos.reservations(original)
        assertEquals(setOf("images/snow-1.webp", "/images/snow-1.webp"), used)
        val removed = original.copy(text = "Removed")
        assertEquals(used, PostPhotos.reservations(removed))
        assertTrue(prepared(removed, numbered).photos.isEmpty())
        assertTrue(PostPhotos.reservations(removed.copy(photos = emptyList())).isEmpty())
        val queued = prepared(base, numbered).photos.single()
        assertEquals(used, setOf(queued.path, queued.url))
        val different = base.copy(photos = listOf(a.copy(sha256 = "e".repeat(64))))
        val placed = PostPhotos.place(moved, different, listOf(0), PictureSpot.Cursor(5), used)
        assertEquals("/images/snow-2.webp", images(placed.draft.text).single().destination)
        assertEquals("other/snow-2.webp", prepared(different, moved, used).photos.single().path)
    }

    @Test fun pastedControlsInDescriptionsBecomeSpacesInBothKindsOfImage() {
        val draft = base.copy(photos = listOf(a.copy(description = "a\tb\u0001c\u007fd\r\ne\u2028f")))
        val placed = PostPhotos.place(numbered, draft, listOf(0), PictureSpot.Cursor(5)).draft
        for (post in listOf(placed, draft)) {
            val image = images(prepared(post, numbered).bytes.decodeToString()).single()
            assertEquals("a b c d e f", (image.firstChild as Text).literal)
        }
    }

    @Test fun UnicodeAndMarkdownPunctuationInThePrefixCannotBreakTheLink() {
        val unusual = profile.copy(media = rule.copy(urlPrefix = "/łódź/(grafiki)"))
        val result = prepared(base, unusual)
        val image = images(result.bytes.decodeToString()).single()
        assertEquals("/%C5%82%C3%B3d%C5%BA/%28grafiki%29/aa/bb/cc/$hash.webp", image.destination)
        assertEquals("public/media/aa/bb/cc/$hash.webp", result.photos.single().path)
    }

    @Test fun placedPhotoReferencesAreMarkdownImagesOnly() {
        val placed = PostPhotos.place(profile, base, listOf(0), PictureSpot.Cursor(base.text.length))
        val draft = placed.draft
        val link = "![View](/media/aa/bb/cc/$hash.webp)"
        assertEquals("Snow.\n\n$link\n\n#Ice #Cold", draft.text)
        assertEquals(1, prepared(draft).photos.size)
        assertEquals(listOf("ice", "cold"), PostRules.splitHashtags(draft.text).tags)
        for (text in listOf("Snow.", "Old `$link`", link.drop(1), "~~~\n$link\n~~~")) {
            assertTrue(prepared(draft.copy(text = text)).photos.isEmpty())
        }
        assertEquals(1, prepared(draft.copy(text = "$link\n$link")).photos.size)
        assertThrows(IllegalArgumentException::class.java) {
            PostPhotos.place(profile, base.copy(text = "~~~\ntext\n~~~"), listOf(0), PictureSpot.Cursor(5))
        }
    }

    @Test fun bundlesKeepRelativeNamesWhenTheirParentMovesAndRootHasNoLeadingSlash() {
        val beside = MediaRule("", "", "beside-post")
        val bundle = folder.copy(bundle = true, fileName = "{slug}/index.md")
        val site = profile.copy(folders = listOf(bundle), media = beside)
        val result = prepared(base, site)
        assertEquals("posts/snow/$hash.webp", result.photos.single().path)
        assertEquals("posts/snow-2/$hash.webp", result.photos.single().atPost("posts/snow-2/index.md"))
        assertTrue(result.bytes.decodeToString().contains("![View]($hash.webp)"))
        val root = profile.copy(folders = listOf(folder.copy(path = "")), defaultFolder = "", media = beside)
        assertEquals("$hash.webp", prepared(base.copy(folder = ""), root).photos.single().path)
        val atRoot = profile.copy(media = rule.copy(urlPrefix = "/"))
        assertTrue(prepared(base, atRoot).bytes.decodeToString().contains("![View](/aa/bb/cc/$hash.webp)"))
    }

    @Test fun repeatedContentMayHaveDifferentCaptionsButSharesAFile() {
        val result = prepared(base.copy(photos = listOf(a, a.copy(description = "Again"))))
        assertEquals(1, result.photos.size)
        val text = result.bytes.decodeToString()
        assertTrue(text.contains("![View]"))
        assertTrue(text.contains("![Again]"))
    }

    @Test fun unsafeOrUnknownTargetsCannotProduceAWrite() {
        for (rule in listOf(MediaRule("", "", "slug-n"), rule.copy(folder = "../escape"),
            rule.copy(folder = ".git/config"), rule.copy(urlPrefix = "//example.invalid"),
            rule.copy(urlPrefix = "/%2e%2e/unsafe"))) {
            val site = profile.copy(media = rule)
            assertFalse(PostFile.validate(site, base, now).isEmpty())
            assertTrue(PostFile.validate(site, base.copy(photos = emptyList()), now).isEmpty())
        }
        for (photo in listOf(a.copy(sha256 = "f"), a.copy(sha256 = hash.uppercase()),
            a.copy(extension = "../post.md"), a.copy(extension = "jpeg"), a.copy(description = "\uD800"))) {
            assertFalse(PostFile.validate(profile, base.copy(photos = listOf(photo)), now).isEmpty())
        }
        val forged = a.copy(placement = PhotoTarget(rule, "../folder.webp"))
        assertFalse(PostFile.validate(profile, base.copy(photos = listOf(forged)), now).isEmpty())
    }

    @Test fun photoOnlyPostsRespectRequiredFieldsAndCountAllPlacements() {
        val full = base.copy(text = "", photos = List(PostPhotos.LIMIT) { a })
        assertTrue(PostFile.validate(profile, full, now).isEmpty())
        val titled = profile.copy(folders = listOf(folder.copy(template = listOf(Field("title", "title", "double")))))
        assertEquals(listOf(PostFile.Problem.Missing("title")), PostFile.validate(titled, full, now))
        val placed = PostPhotos.place(profile, full, listOf(0), PictureSpot.Cursor(0)).draft
        assertTrue(PostFile.validate(profile, placed, now).isEmpty())
        val over = placed.copy(photos = placed.photos + b)
        assertFalse(PostFile.validate(profile, over, now).isEmpty())
        assertFalse(PostFile.validate(profile, base.copy(text = "~~~\ncode"), now).isEmpty())
    }
}
