package pl.rycerz.wpisnik.core.post

import java.time.OffsetDateTime
import org.eclipse.jgit.lib.FileMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.FixtureTree
import pl.rycerz.wpisnik.core.site.SiteDetect
import pl.rycerz.wpisnik.core.site.SiteLearn
import pl.rycerz.wpisnik.core.site.folder

class PostFileTest {
    private fun learn(t: FixtureTree) = SiteLearn.learn(SiteDetect.detect(t.paths), t.entries, t::read)
    private val profile = learn(FixtureTree.resource("sites/astro"))     // real, unmodified learned profiles only
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private fun new(title: String, draft: Boolean, tags: List<String> = listOf("bridge"), description: String = title, language: String? = "en", body: String = "Body.\n") =
        PostFile.NewPost(title, description, tags, language, draft, time, body)

    @Test fun filenamePatternsLeaveTheSelectedFolderLiteral() {
        val dir = "content/{slug}"
        val folder = learn(FixtureTree.of("hugo.toml" to "",
            "$dir/old/index.md" to "---\ntitle: Old\ndate: 2026-01-02\n---\n")).folder(dir)
        assertTrue(folder.detected && folder.bundle)
        assertEquals("$dir/my-news/index.md", PostFile.render(folder, new("My News", false)).path)
    }

    @Test fun learnedTomlTableIsKeptWithoutWritingAnArrayAtTheSameKey() {
        val files = (1..3).map { day -> "p$day.md" to
            "+++\ntitle = 'Sample'\ndate = 2026-03-0$day\n[tags]\ngroup = 'notes'\n+++\n" }
        val folder = learn(FixtureTree.of(*files.toTypedArray())).folder("")
        val rendered = PostFile.render(folder, new("News", false)).text
        val parsed = requireNotNull(FrontMatter.parse(rendered)).frontMatter
        assertEquals("notes", parsed.scalar("tags.group"))
        assertEquals(null, parsed.list("tags"))
        val conflict = folder.copy(template = folder.template + Field("tags", "tags", "inline plain"))
        assertThrows(IllegalArgumentException::class.java) { PostFile.render(conflict, new("News", false)) }
    }

    @Test fun languageTagsSurviveLearningFromRenderedPosts() {
        val seed = FixtureTree.of("astro.config.mjs" to "", "src/content/blog/seed.md" to
            "---\ntitle: Old\npubDate: 2026-01-02\nlanguage: en\ntags: [en]\n---\n")
        val folder = learn(seed).folder("src/content/blog")
        assertTrue(folder.languageAsTag)
        val updates = listOf("First", "Second").map { title ->
            PostFile.render(folder, new(title, false, tags = listOf("EN")))
        }
        val learned = learn(FixtureTree(seed.files + updates.associate { it.path to it.text.toByteArray() })).folder(folder.path)
        assertTrue(learned.languageAsTag)
        val next = PostFile.render(learned, new("Third", false, tags = emptyList()))
        assertEquals(listOf("en"), requireNotNull(FrontMatter.parse(next.text)).frontMatter.list("tags"))
    }

    @Test fun invalidUserTextIsRejectedEvenWhenItsFieldIsAbsent() {
        val folder = learn(FixtureTree.of("a.md" to "---\ntitle: Old\ndate: 2026-01-02\n---\n")).folder("")
        val post = new("News", false)
        for (invalid in listOf(post.copy(description = "\uD800"), post.copy(tags = listOf("\uDC00")), post.copy(language = "\uD800"))) {
            assertThrows(IllegalArgumentException::class.java) { PostFile.render(folder, invalid) }
        }
    }

    @Test fun nativeTomlDatesRequireARepresentableYear() {
        val folder = learn(FixtureTree.of("p.md" to "+++\ntitle = 'Old'\ndate = 2026-04-03\n+++\n")).folder("")
        for (year in listOf(-1, 10000)) {
            assertThrows(IllegalArgumentException::class.java) {
                PostFile.render(folder, new("News", false).copy(time = time.withYear(year)))
            }
        }
        val supported = PostFile.render(folder, new("News", false).copy(time = time.withYear(9999))).text
        assertEquals("plain", requireNotNull(FrontMatter.parse(supported)).frontMatter.style("date"))
    }

    @Test fun nativeYamlDatesRequireAPortableCalendarYear() {
        fun folder(date: String) = learn(FixtureTree.of("p.md" to "---\ntitle: Old\ndate: $date\n---\n")).folder("")
        val dates = listOf("2026-04-03", "2026-04-03T10:00:00Z", "2026-04-03T10:00:00.123Z", "2026-04-03T10:00:00+01:00")
        for (sample in dates) {
            val learned = folder(sample)
            for (year in listOf(-1, 0, 50, 99, 10000)) {
                assertThrows(IllegalArgumentException::class.java) {
                    PostFile.render(learned, new("News", false).copy(time = time.withYear(year)))
                }
            }
            for (year in listOf(100, 9999)) {
                val rendered = PostFile.render(learned, new("News", false).copy(time = time.withYear(year)))
                assertEquals("plain", requireNotNull(FrontMatter.parse(rendered.text)).frontMatter.style("date"))
            }
        }
        val quoted = PostFile.render(folder("'2026-04-03'"), new("News", false).copy(time = time.withYear(50)))
        assertTrue(quoted.text.contains("date: '0050-12-02'"))
    }

    @Test fun nativeYamlTimestampsCheckTheFormattedUtcYearAndOffset() {
        fun render(date: String, at: String) = PostFile.render(
            learn(FixtureTree.of("p.md" to "---\ntitle: Old\ndate: $date\n---\n")).folder(""),
            new("News", false).copy(time = OffsetDateTime.parse(at)),
        )
        val utc = "2026-04-03T10:00:00Z"
        assertThrows(IllegalArgumentException::class.java) { render(utc, "0100-01-01T00:01:00+01:00") }
        assertTrue(render(utc, "0099-12-31T23:59:00-01:00").text.contains("date: 0100-01-01T00:59:00Z"))
        val offset = "2026-04-03T10:00:00+01:00"
        for (sign in listOf("+", "-")) {
            assertThrows(IllegalArgumentException::class.java) { render(offset, "2026-04-03T10:00:00${sign}00:29") }
            assertTrue(render(offset, "2026-04-03T10:00:00${sign}00:30").text.contains("10:00:00${sign}00:30"))
        }
    }

    @Test fun learnedTomlDateFormatsRoundTripThroughTheWriter() {
        val samples = listOf(
            listOf("'1 January 2026'", "'1 December 2025'") to "2 December 2026",
            listOf("'1 Jan 2026'", "'1 Dec 2025'") to "2 Dec 2026",
            listOf("'2026-01-01 03:04:05 +0000'", "'2025-12-01 03:04:05 +0000'") to "2026-12-02 14:05:12 +0100",
        )
        for ((older, expected) in samples) {
            val dates = listOf("2026-01-03T03:04:05+00:00", "2026-01-02") + older
            val files = dates.mapIndexed { i, date -> "content/blog/p$i.md" to "+++\ntitle = 'Post'\ndate = $date\n+++\n" }
            val tree = FixtureTree.of("config.toml" to "", "templates/index.html" to "", *files.toTypedArray())
            val folder = learn(tree).folder("content/blog")
            val result = PostFile.render(folder, new("Next", false))
            val parsed = requireNotNull(FrontMatter.parse(result.text)) { result.text }
            assertEquals(expected, parsed.frontMatter.scalar("date"))
            assertEquals("single", parsed.frontMatter.style("date"))
            assertEquals(result.text, parsed.frontMatter.text + parsed.body)
        }
    }

    @Test fun newPostInTheHandwrittenFolder() {
        val r = PostFile.render(profile.folder("src/content/post"), PostFile.NewPost("Rain over the old bridge",
            "Rain over the old bridge. The square was empty.", listOf("bridge"), "en", false, time, "Rain over the old bridge. The square was empty.\n"))
        assertEquals("src/content/post/rain-over-the-old-bridge.md", r.path)
        assertEquals("---\ntitle: \"Rain over the old bridge\"\ndescription: \"Rain over the old bridge. The square was empty.\"\n" +
            "publishDate: \"2026-12-02T13:05:12.000Z\"\ntags: [\"bridge\", \"en\"]\nauthor: \"Ola\"\nlanguage: \"en\"\n---\n\n" +
            "Rain over the old bridge. The square was empty.\n", r.text)
        val patched = FrontMatter.parse(r.text)!!.let { it.frontMatter.with("title", "Other").text + it.body }
        assertEquals(r.text.replace("title: \"Rain over the old bridge\"\n", "title: \"Other\"\n"), patched)
    }

    @Test fun publicNoteInTheImportedFolderWritesTheSampledLiteral() {
        val notes = profile.folder("src/content/pleroma")
        val r = PostFile.render(notes, new("Most nad rzeką", false, listOf("most"), "Most nad rzeką: rano pusto.", "pl", "Most nad rzeką: rano pusto.\n"))
        assertEquals("src/content/pleroma/most-nad-rzeka.md", r.path)
        assertEquals("---\ntitle: Most nad rzeką\ndescription: 'Most nad rzeką: rano pusto.'\npublishDate: '2026-12-02T13:05:12.000Z'\n" +
            "language: pl\ntags:\n  - most\n  - pl\ndraft: false\nauthor: Ola\n---\n\nMost nad rzeką: rano pusto.\n", r.text)
        assertEquals(r.text, FrontMatter.parse(r.text)!!.let { it.frontMatter.text + it.body })
        assertThrows(IllegalArgumentException::class.java) { PostFile.render(notes, new("Most", true, language = "pl")) }   // no rule: Draft is not offered
    }

    @Test fun nativeDraftWithoutASampledFlag() {
        val hugo = learn(FixtureTree.of("hugo.toml" to "", "content/posts/a.md" to "---\ntitle: \"A\"\ndate: 2026-01-02T10:00:00+01:00\n---\n\nx\n",
            "content/posts/b.md" to "---\ntitle: \"B\"\ndate: 2026-01-03T10:00:00+01:00\n---\n\nx\n")).folder("content/posts")
        val head = "---\ntitle: \"Rain over the old bridge\"\ndate: 2026-12-02T14:05:12+01:00\n"
        assertEquals(head + "draft: true\n---\n\nBody.\n", PostFile.render(hugo, new("Rain over the old bridge", true, emptyList(), language = null)).text)
        assertEquals(head + "---\n\nBody.\n", PostFile.render(hugo, new("Rain over the old bridge", false, emptyList(), language = null)).text)
        val jekyll = learn(FixtureTree.of("_config.yml" to "", "_posts/2026-01-30-walk.md" to "---\ntitle: \"Walk\"\ndate: 2026-01-30 10:00:00 +0100\n---\n")).folder("_posts")
        val r = PostFile.render(jekyll, new("Rain over the old bridge", true, emptyList(), language = null))
        assertEquals("_posts/2026-12-02-rain-over-the-old-bridge.md", r.path)
        assertEquals("---\ntitle: \"Rain over the old bridge\"\ndate: 2026-12-02 14:05:12 +0100\npublished: false\n---\n\nBody.\n", r.text)
    }

    @Test fun sampledDraftKeyIsWrittenOnceInItsPlace() {
        val f = learn(FixtureTree.of("hugo.toml" to "",
            "content/posts/a.md" to "---\ntitle: \"A\"\ndraft: true\ndate: 2026-01-02T10:00:00+01:00\n---\n",
            "content/posts/b.md" to "---\ntitle: \"B\"\ndraft: false\ndate: 2026-01-03T10:00:00+01:00\n---\n")).folder("content/posts")
        assertEquals(DraftRule("draft", "true", "false"), f.draft)
        val d = PostFile.render(f, new("X", true, emptyList(), language = null)).text
        assertEquals("---\ntitle: \"X\"\ndraft: true\ndate: 2026-12-02T14:05:12+01:00\n---\n\nBody.\n", d)
        assertEquals(d.replace("draft: true", "draft: false"), PostFile.render(f, new("X", false, emptyList(), language = null)).text)
    }

    @Test fun generatorDraftsKeepTheirPhotosAndTagsThroughATitleEdit() {
        val hash = "a".repeat(64)
        fun check(tree: FixtureTree, generator: String, path: String, header: String, image: String, url: String) {
            val site = learn(tree)
            assertEquals(path, generator, site.generator)
            val folder = site.folder(site.defaultFolder)
            val draft = PostDraft("Waves.\n\n#bay", folder.path, title = "Sea", draft = true,
                photos = listOf(DraftPhoto(hash, "webp", "View")))
            val preview = PostFile.render(folder, PostFile.newPost(folder, draft, time))
            val post = PostFile.prepare(site, draft, time)
            val expected = "$header\n\nWaves.\n\n![View]($url)\n"
            assertEquals(path, preview.path)
            assertEquals(path, "$header\n\nWaves.\n", preview.text)
            assertEquals(path, post.renderedPath)
            assertEquals(path, expected, post.bytes.decodeToString())
            assertEquals(image, post.photos.single().atPost(path))
            val entry = TreeEntry(path, Publishers.blobId(post.bytes), FileMode.REGULAR_FILE.bits)
            val opened = OpenedPost.open(site, entry, post.bytes)
            assertTrue(path, opened.initial.draft.draft)
            assertEquals(image, opened.photos.single().path)
            val edit = opened.initial.copy(draft = opened.initial.draft.copy(title = "Lake"))
            assertEquals(path, expected.replace("Sea", "Lake"), opened.render(edit)!!.bytes.decodeToString())
        }

        val yaml = "---\ntitle: Sea\ndate: 2026-12-02\ntags: [bay]\n"
        val toml = "+++\ntitle = \"Sea\"\ndate = 2026-12-02\ndraft = true\n"
        val taxonomies = "$toml\n[taxonomies]\ntags = [\"bay\"]\n+++"
        fun seed(header: String) = header.replace("Sea", "Old").replace("2026-12-02", "2026-01-01")
            .replace("bay", "lake").replace("draft = true", "draft = false")
        val hugo = "hugo.toml" to ""
        val zola = arrayOf("config.toml" to "", "templates/index.html" to "")
        check(FixtureTree.of(hugo, "content/posts/old.md" to "${seed(yaml)}---\n\n![](/pictures/old.webp)\n",
            "static/pictures/old.webp" to ""), "hugo", "content/posts/sea.md", yaml + "draft: true\n---",
            "static/pictures/sea-1.webp", "/pictures/sea-1.webp")
        val bundle = toml + "tags = [\"bay\"]\n+++"
        check(FixtureTree.of(hugo, "content/posts/old/index.md" to "${seed(bundle)}\n\n![](old.webp)\n",
            "content/posts/old/old.webp" to ""), "hugo", "content/posts/sea/index.md", bundle,
            "content/posts/sea/$hash.webp", "$hash.webp")
        check(FixtureTree.of("_config.yml" to "", "_posts/2026-01-01-old.md" to "${seed(yaml)}---\n"),
            "jekyll", "_posts/2026-12-02-sea.md", yaml + "published: false\n---",
            "assets/images/sea-1.webp", "/assets/images/sea-1.webp")
        check(FixtureTree.of(*zola, "content/blog/2026-01-01-old.md" to "${seed(taxonomies)}\n"),
            "zola", "content/blog/2026-12-02-sea.md", taxonomies, "static/images/sea-1.webp", "/images/sea-1.webp")
        check(FixtureTree.of(*zola, "content/blog/old/index.md" to "${seed(taxonomies)}\n"),
            "zola", "content/blog/sea/index.md", taxonomies, "content/blog/sea/$hash.webp", "$hash.webp")
    }

    @Test fun emptyPresetFolders() {
        val astro = learn(FixtureTree.of("astro.config.mjs" to ""))
        assertEquals("---\ntitle: \"Rain over the old bridge\"\ndescription: \"x\"\npubDate: 2026-12-02T14:05:12+01:00\n---\n\nBody.\n",
            PostFile.render(astro.folder(astro.defaultFolder), new("Rain over the old bridge", false, description = "x")).text)   // no tags: "if seen"
        val zola = learn(FixtureTree.of("config.toml" to "", "content/.keep" to "", "templates/index.html" to ""))
        val r = PostFile.render(zola.folder(zola.defaultFolder), new("Rain over the old bridge", false, language = null))
        assertEquals("content/blog/rain-over-the-old-bridge.md", r.path)
        assertEquals("+++\ntitle = \"Rain over the old bridge\"\ndate = 2026-12-02T14:05:12+01:00\ndraft = false\n\n[taxonomies]\ntags = [\"bridge\"]\n+++\n\nBody.\n", r.text)
        val root = learn(FixtureTree.of("a.md" to "---\ntitle: \"A\"\ndate: 2026-01-02\n---\n\nx\n"))
        assertEquals("", root.defaultFolder)
        assertEquals("rain-over-the-old-bridge.md", PostFile.render(root.folder(""), new("Rain over the old bridge", false, language = null)).path)
    }

    @Test fun nativeRuleIsWrittenOnceDespiteACompetingSampledKey() {
        val jekyll = learn(FixtureTree.of("_config.yml" to "",
            "_posts/2026-01-30-a.md" to "---\ntitle: \"A\"\ndate: 2026-01-30 10:00:00 +0100\ndraft: true\n---\n",
            "_posts/2026-01-31-b.md" to "---\ntitle: \"B\"\ndate: 2026-01-31 10:00:00 +0100\ndraft: true\n---\n")).folder("_posts")
        assertEquals("---\ntitle: \"X\"\ndate: 2026-12-02 14:05:12 +0100\npublished: false\n---\n\nBody.\n", PostFile.render(jekyll, new("X", true, emptyList(), language = null)).text)
        assertEquals("---\ntitle: \"X\"\ndate: 2026-12-02 14:05:12 +0100\n---\n\nBody.\n", PostFile.render(jekyll, new("X", false, emptyList(), language = null)).text)
        val hugo = learn(FixtureTree.of("hugo.toml" to "",
            "content/posts/a.md" to "---\ntitle: \"A\"\ndate: 2026-01-02T10:00:00+01:00\npublished: false\n---\n",
            "content/posts/b.md" to "---\ntitle: \"B\"\ndate: 2026-01-03T10:00:00+01:00\npublished: false\n---\n")).folder("content/posts")
        assertEquals("---\ntitle: \"X\"\ndate: 2026-12-02T14:05:12+01:00\ndraft: true\n---\n\nBody.\n", PostFile.render(hugo, new("X", true, emptyList(), language = null)).text)
    }

    @Test fun constantsKeepTheirTypeAndControlCharactersAreEscaped() {
        val r = PostFile.render(learn(FixtureTree.MIXED_FORMATS).folder("content/posts"), new("Rain", false, listOf("a"), language = null)).text
        assertEquals("+++\ntitle = \"Rain\"\ndate = 2026-12-02T14:05:12+01:00\nfeatured = false\ntags = [\"a\"]\n+++\n\nBody.\n", r)
        val fm = FrontMatter.parse(r)!!.frontMatter; assertEquals("plain", fm.style("featured")); assertEquals("false", fm.scalar("featured"))
        val notes = PostFile.render(profile.folder("src/content/pleroma"), new("a\u0007b\u007F", false, emptyList(), "x", "pl")).text
        assertTrue(notes, notes.startsWith("---\ntitle: \"a\\u0007b\\u007F\"\ndescription: 'x'\n"))
        assertTrue(notes, notes.contains("\ndraft: false\nauthor: Ola\n"))      // plain sampled literals, bare
        val n = FrontMatter.parse(notes)!!.frontMatter
        assertEquals("a\u0007b\u007F", n.scalar("title")); assertEquals("plain", n.style("draft")); assertEquals("plain", n.style("author"))
    }

    @Test fun valuesNeverChangeType() {
        val notes = profile.folder("src/content/pleroma")
        val r = PostFile.render(notes, new("true", false, listOf("2024", "a, b"), "Line one\nLine two", "pl"))
        assertTrue(r.text, r.text.startsWith("---\ntitle: 'true'\ndescription: \"Line one\\nLine two\"\n"))
        assertTrue(r.text, r.text.contains("tags:\n  - '2024'\n  - 'a, b'\n  - pl\n"))
        val fm = FrontMatter.parse(r.text)!!.frontMatter
        assertEquals("true", fm.scalar("title")); assertEquals("Line one\nLine two", fm.scalar("description")); assertEquals(listOf("2024", "a, b", "pl"), fm.list("tags"))
    }

    @Test fun draftWhereTheSiteCannotHideItIsRefused() {
        assertThrows(IllegalArgumentException::class.java) {
            PostFile.render(profile.folder("src/content/post"), PostFile.NewPost("x", "x", emptyList(), "en", true, time, "x\n"))
        }
    }

    // Contract addition 9 (c): the folder as Task 20a's switch leaves it, with the astro preset's draft key
    @Test fun aSwitchedOnFolderWritesThePresetKey() {
        val post = profile.folder("src/content/post").copy(draft = DraftRule("draft", "true", "false"))
        val head = "---\ntitle: \"X\"\ndescription: \"X\"\npublishDate: \"2026-12-02T13:05:12.000Z\"\ntags: [\"en\"]\nauthor: \"Ola\"\nlanguage: \"en\"\n"
        assertEquals(head + "draft: true\n---\n\nBody.\n", PostFile.render(post, new("X", true, emptyList())).text)
        assertEquals(head + "---\n\nBody.\n", PostFile.render(post, new("X", false, emptyList())).text)   // no draft key in the template: Public writes none
        val both = post.copy(template = post.template + Field("published", "draft", "plain", "true"))   // a draft-kind key other than the rule's
        assertEquals(head + "draft: true\n---\n\nBody.\n", PostFile.render(both, new("X", true, emptyList())).text)
        assertEquals(head + "---\n\nBody.\n", PostFile.render(both, new("X", false, emptyList())).text)
    }

    // Contract addition 20: exact bytes, and a YAML reader other than FrontMatter (Task 8's independentYaml) reads the same strings
    @Test fun lineBreakCharactersAreEscapedInEveryStyle() {
        val notes = PostFile.render(profile.folder("src/content/pleroma"), new("a\u2028b", false, listOf("c\u0085d"), "e\u2029f", "pl")).text
        assertTrue(notes, notes.startsWith("---\ntitle: \"a\\u2028b\"\ndescription: \"e\\u2029f\"\n"))
        assertTrue(notes, notes.contains("tags:\n  - \"c\\u0085d\"\n  - pl\n"))
        val doc = independentYaml(FrontMatter.parse(notes)!!.frontMatter.text)
        assertEquals("a\u2028b", doc["title"]); assertEquals("e\u2029f", doc["description"]); assertEquals(listOf("c\u0085d", "pl"), doc["tags"])
        assertEquals(false, doc["draft"])                                                           // the sampled literal stays a boolean
        assertThrows(IllegalArgumentException::class.java) { PostFile.render(profile.folder("src/content/post"), new("a\uDC00", false)) }
    }

    @Test fun emptyTomlArrayLearnsPlainButNewItemsAreStrings() {
        val f = learn(FixtureTree.of("hugo.toml" to "", "content/posts/a/index.md" to
            "+++\ntitle = \"A\"\ndate = 2026-01-02T10:00:00+01:00\ntags = []\n+++\n")).folder("content/posts")
        assertEquals("inline plain", f.template.single { it.kind == "tags" }.style)
        val r = PostFile.render(f, new("Łódź 🚐", false, listOf("42", "true", "2026-12-02", "a\u2028b"), body = ""))
        assertEquals("content/posts/lodz/index.md", r.path)
        assertEquals("+++\ntitle = \"Łódź 🚐\"\ndate = 2026-12-02T14:05:12+01:00\n" +
            "tags = [\"42\", \"true\", \"2026-12-02\", \"a\\u2028b\"]\n+++\n\n", r.text)
        assertEquals(listOf("42", "true", "2026-12-02", "a\u2028b"), FrontMatter.parse(r.text)!!.frontMatter.list("tags"))
        assertTrue(PostFile.render(f, new("X", false, emptyList())).text.contains("\ntags = []\n"))
    }

    @Test fun tomlDraftWithoutSampleIsRootBeforeTables() {
        val f = learn(FixtureTree.of("config.toml" to "", "templates/index.html" to "",
            "content/blog/a.md" to "+++\ntitle = 'A'\ndate = 2026-01-02\n[taxonomies]\ntags = ['x']\n+++\n")).folder("content/blog")
        val tail = "\n[taxonomies]\ntags = ['x']\n+++\n\nBody.\n"
        val head = "+++\ntitle = 'X'\ndate = 2026-12-02\n"
        assertEquals(head + "draft = true\n" + tail, PostFile.render(f, new("X", true, listOf("x"))).text)
        assertEquals(head + tail, PostFile.render(f, new("X", false, listOf("x"))).text)
    }

    @Test fun exactBodyAndLanguageTagCase() {
        val f = profile.folder("src/content/post")
        val body = "\r\n\tindented 🚐  \r\n---\r\nlast line"
        val r = PostFile.render(f, new("X", false, listOf("EN", "bridge"), body = body))
        assertEquals("---\ntitle: \"X\"\ndescription: \"X\"\npublishDate: \"2026-12-02T13:05:12.000Z\"\n" +
            "tags: [\"EN\", \"bridge\"]\nauthor: \"Ola\"\nlanguage: \"en\"\n---\n\n" + body, r.text)
        val withoutLanguage = PostFile.render(f, new("X", false, emptyList(), language = null))
        val fm = FrontMatter.parse(withoutLanguage.text)!!.frontMatter
        assertEquals(emptyList<String>(), fm.list("tags"))
        assertTrue("language" !in fm.keys)
    }

    @Test fun pathUsesTheLocalDateNotTheUtcDate() {
        val f = learn(FixtureTree.of("_config.yml" to "", "_posts/.keep" to "")).folder("_posts")
        val local = new("X", false).copy(time = OffsetDateTime.parse("2026-01-02T00:15:00+14:00"))
        assertEquals("_posts/2026-01-02-x.md", PostFile.render(f, local).path)
    }

    @Test fun learnedPlainLiteralsAndMissingDraftValue() {
        val f = learn(FixtureTree.of("astro.config.mjs" to "", *(1..3).map { i ->
            "src/content/post/$i.md" to "---\ntitle: Sample\npubDate: 2026-01-02\npriority: 10\ndraft: [false]\n---\n"
        }.toTypedArray())).folder("src/content/post")
        assertEquals(Field("draft", "draft", "plain"), f.template.single { it.kind == "draft" })
        val r = PostFile.render(f, new("X", false))
        assertEquals("---\ntitle: X\npubDate: 2026-12-02\npriority: 10\n---\n\nBody.\n", r.text)
        assertEquals(10, independentYaml(FrontMatter.parse(r.text)!!.frontMatter.text)["priority"])
    }

    @Test fun invalidKindsAndUnpairedSurrogatesAreRefused() {
        val f = profile.folder("src/content/post")
        assertThrows(IllegalArgumentException::class.java) {
            PostFile.render(f.copy(template = f.template + Field("writer", "author", "plain")), new("X", false))
        }
        for (post in listOf(new("X", false, listOf("a\uD800")), new("X", false, description = "b\uDC00"),
            new("X", false, language = "\uD800"), new("X", false, body = "Body.\uDC00"))) {
            assertThrows(IllegalArgumentException::class.java) { PostFile.render(f, post) }
        }
    }
}
