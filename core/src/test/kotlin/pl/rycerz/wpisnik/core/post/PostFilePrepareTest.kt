package pl.rycerz.wpisnik.core.post

import java.time.OffsetDateTime
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.post.PostFile.Layout
import pl.rycerz.wpisnik.core.post.PostFile.Problem
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.FixtureTree
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.SiteDetect
import pl.rycerz.wpisnik.core.site.SiteLearn
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.core.site.folder

class PostFilePrepareTest {
    private fun learn(t: FixtureTree) = SiteLearn.learn(SiteDetect.detect(t.paths), t.entries, t::read)
    private val profile = learn(FixtureTree.resource("sites/astro"))
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val post = profile.folder("src/content/post")
    private val bridge = "Rain over the old bridge. The square was empty.\n\n#Bridge\n"
    private val golden = "---\ntitle: \"Rain over the old bridge\"\ndescription: \"Rain over the old bridge. The square was empty.\"\n" +
        "publishDate: \"2026-12-02T13:05:12.000Z\"\ntags: [\"bridge\", \"en\"]\nauthor: \"Ola\"\nlanguage: \"en\"\n---\n\n" +
        "Rain over the old bridge. The square was empty.\n"

    private fun draft(text: String = bridge, folder: String = "src/content/post", title: String? = null, description: String? = null,
        language: String? = "en", draft: Boolean = false) = PostDraft(text, folder, title, description, language, draft)

    private fun with(folder: Folder): SiteProfile = profile.copy(folders = profile.folders.map { if (it.path == folder.path) folder else it })

    @Test fun newPostDerivesTitleDescriptionAndTags() {
        val p = PostFile.newPost(post, draft(), time)
        assertEquals("Rain over the old bridge", p.title)
        assertEquals("Rain over the old bridge. The square was empty.", p.description)
        assertEquals(listOf("bridge"), p.tags)
        assertEquals("Rain over the old bridge. The square was empty.\n", p.body)
        assertEquals("en", p.language)
        assertEquals(false, p.draft)
        assertEquals(time, p.time)
    }

    @Test fun typedFieldsWinAndBlankIsAutomatic() {
        assertEquals("Bridge", PostFile.newPost(post, draft(title = "  Bridge  "), time).title)
        assertEquals("Rain over the old bridge", PostFile.newPost(post, draft(title = " "), time).title)
        assertEquals("Bridge", PostFile.newPost(post, draft(description = "  Bridge  "), time).description)
        assertEquals("Rain over the old bridge. The square was empty.", PostFile.newPost(post, draft(description = " "), time).description)
    }

    @Test fun automaticTitleUsesTheFolderLimitOrSixty() {
        assertEquals("Rain over the old...", PostFile.newPost(post.copy(titleLimit = 20), draft(), time).title)
        val long = "The long road from the harbour up to the old hills was wet and quiet all morning.\n"
        val title = PostFile.newPost(post.copy(titleLimit = null), draft(text = long), time).title
        assertEquals("The long road from the harbour up to the old hills was we...", title)
        assertEquals(60, title.length)
    }

    @Test fun preparedFileOfTheWorkedExample() {
        val prepared = PostFile.prepare(profile, draft(), time)
        assertEquals("src/content/post/rain-over-the-old-bridge.md", prepared.renderedPath)
        assertEquals(Layout("src/content/post", "{slug}.md", false), prepared.layout)
        assertEquals("post: Rain over the old bridge", prepared.message)
        assertEquals("Rain over the old bridge", prepared.title)
        assertNull(prepared.draftRule)
        assertArrayEquals(golden.encodeToByteArray(), prepared.bytes)
        assertEquals("0fa3e2d08ae6822a5b8979ff89757196e7fb8c29", Publishers.blobId(prepared.bytes))
    }

    @Test fun preparedDraftCarriesItsRule() {
        val rule = DraftRule("draft", "true", "false")
        val site = with(post.copy(draft = rule))
        assertEquals(rule, PostFile.prepare(site, draft(draft = true), time).draftRule)
        assertNull(PostFile.prepare(site, draft(draft = false), time).draftRule)
    }

    @Test fun emptyPostIsRefused() {
        for (text in listOf("#bridge\n", "  \n")) {
            assertEquals(Problem.Empty, PostFile.validate(profile, draft(text = text), time).first())
        }
    }

    @Test fun missingRequiredFields() {
        assertEquals(listOf(Problem.Missing("language")), PostFile.validate(profile, draft(language = null), time))
        assertEquals(listOf(Problem.Missing("title"), Problem.Missing("description")),
            PostFile.validate(profile, draft(text = "```\ncode\n```\n"), time))
    }

    @Test fun titleOverTheLimit() {
        val site = with(post.copy(titleLimit = 60))
        assertEquals(listOf(Problem.TitleTooLong(60, 61)), PostFile.validate(site, draft(title = "a".repeat(61)), time))
        val emoji = "a".repeat(59) + "\uD83D\uDE90"
        assertEquals(61, emoji.length)
        assertEquals(listOf(Problem.TitleTooLong(60, 61)), PostFile.validate(site, draft(title = emoji), time))
    }

    @Test fun badStoredLimitIsAProblem() {
        val bad = post.copy(titleLimit = 3)
        assertEquals(listOf(Problem.BadTitleLimit), PostFile.validate(with(bad), draft(), time))
        assertThrows(IllegalArgumentException::class.java) { PostFile.newPost(bad, draft(), time) }
    }

    @Test fun draftWhereTheFolderOffersNone() {
        assertEquals(listOf(Problem.DraftNotOffered), PostFile.validate(profile, draft(folder = "src/content/pleroma", draft = true), time))
    }

    @Test fun unknownFolder() {
        assertEquals(listOf(Problem.UnknownFolder), PostFile.validate(profile, draft(folder = "nowhere"), time))
    }

    @Test fun unrenderableTextIsAProblem() {
        assertEquals(listOf(Problem.Unrenderable), PostFile.validate(profile, draft(text = "Zdanie \uD800 dalej.\n"), time))
    }

    @Test fun prepareRefusesWhatValidateRefuses() {
        assertThrows(IllegalArgumentException::class.java) { PostFile.prepare(profile, draft(text = "  \n"), time) }
    }

    @Test fun freePathTakesOnlyExactPaths() {
        val flat = Layout("src/content/post", "{slug}.md", false)
        val rain = "src/content/post/rain.md"
        assertEquals("src/content/post/rain-2.md", PostFile.freePath(flat, rain, listOf(rain)))
        assertEquals("src/content/post/rain-3.md", PostFile.freePath(flat, rain, listOf(rain, "src/content/post/rain-2.md")))
        for (other in listOf("src/content/post/Rain.md", "src/content/post/rain.mdx", "src/content/pleroma/rain.md")) {
            assertEquals(rain, PostFile.freePath(flat, rain, listOf(other)))
        }
    }

    @Test fun freePathHandlesBundles() {
        val bundle = Layout("content/posts", "{slug}/index.md", true)
        for (taken in listOf("content/posts/rain/index.md", "content/posts/rain/cover.webp", "content/posts/rain")) {
            assertEquals("content/posts/rain-2/index.md", PostFile.freePath(bundle, "content/posts/rain/index.md", listOf(taken)))
        }
    }

    @Test fun freePathKeepsTheChangeablePart() {
        val jekyll = Layout("_posts", "{yyyy}-{mm}-{dd}-{slug}.md", false)
        assertEquals("_posts/2026-12-02-rain-2.md", PostFile.freePath(jekyll, "_posts/2026-12-02-rain.md", listOf("_posts/2026-12-02-rain.md")))
        val notes = Layout("notes", "{yyyy}-{mm}-{dd}.md", false)
        assertEquals("notes/2026-12-02-2.md", PostFile.freePath(notes, "notes/2026-12-02.md", listOf("notes/2026-12-02.md")))
    }

    @Test fun overlappingFoldersChangeTheirOwnPart() {
        val taken = listOf("posts/rain/index.md")
        assertEquals("posts/rain-2/index.md", PostFile.freePath(Layout("posts", "{slug}/index.md", true), "posts/rain/index.md", taken))
        assertEquals("posts/rain/index-2.md", PostFile.freePath(Layout("posts/rain", "{slug}.md", false), "posts/rain/index.md", taken))
    }

    @Test fun noFreeNameIsNull() {
        assertNull(PostFile.freePath(Layout("src/content/post", "{slug}.md", false), "src/content/post/rain.md", listOf("src/content/post")))
    }

    @Test fun messageIsOneLine() {
        assertEquals("post: Rain over the bridge", PostFile.message("post", "Rain\nover  the\u0007bridge", "src/content/post/rain.md"))
        for (blank in listOf("", " \n\t\u0007 ")) {
            assertEquals("post: rain-over-the-old-bridge", PostFile.message("post", blank, "src/content/post/rain-over-the-old-bridge.md"))
        }
    }
}
