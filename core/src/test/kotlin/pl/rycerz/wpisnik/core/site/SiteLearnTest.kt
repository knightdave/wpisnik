package pl.rycerz.wpisnik.core.site

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.TreeEntry

class SiteLearnTest {
    private fun learn(t: FixtureTree) = SiteLearn.learn(SiteDetect.detect(t.paths), t.entries, t::read)

    @Test fun skippedLiteralFolderUsesThePresetFilename() {
        val tree = FixtureTree.of("hugo.toml" to "", "content/posts/a/index.mdx" to "")
        val folder = SiteLearn.learn(SiteDetect.detect(tree.paths), tree.entries) { null }.folder("content/posts")
        assertTrue(folder.detected)
        assertEquals("{slug}.md", folder.fileName)
        assertFalse(folder.bundle)
    }

    @Test fun undetectedDefaultKeepsItsDraftEvidenceAndUsesThePresetFilename() {
        val tree = FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a/index.md" to
            "---\ntitle: hi\npublished: false\n---\n")
        val profile = learn(tree)
        val folder = profile.folder(profile.defaultFolder)
        assertEquals(1, profile.folders.count { it.path == folder.path })
        assertFalse(folder.detected)
        assertTrue(folder.listed)
        assertEquals(DraftRule("published", "false", "true"), folder.draft)
        assertEquals("{slug}.md", folder.fileName)
        assertFalse(folder.bundle)
    }

    private fun folderWithLiterals(key: String, literals: List<String>): Folder {
        val posts = literals.mapIndexed { i, literal ->
            val date = "2026-01-" + (i + 1).toString().padStart(2, '0')
            "src/content/blog/p$i.md" to "---\ntitle: Post\ndate: $date\n$key: $literal\n---\n"
        }
        return learn(FixtureTree.of("astro.config.mjs" to "", *posts.toTypedArray())).folder("src/content/blog")
    }

    @Test fun draftValuesVoteIndependentlyOfSingleAndDoubleQuotes() {
        val votes = List(3) { "'true'" } + List(3) { "\"true\"" } + List(4) { "\"false\"" }
        val folder = folderWithLiterals("draft", votes)
        assertNull(folder.draft)
        assertEquals(Field("draft", "draft", "double", "true"), folder.template.single { it.key == "draft" })

        val mixed = folderWithLiterals("draft", listOf("true", "true", "'true'", "\"false\"", "'false'", "'false'"))
        assertEquals(Field("draft", "draft", "single", "false"), mixed.template.single { it.key == "draft" })
        val tied = folderWithLiterals("draft", listOf("'false'", "false"))
        assertEquals(Field("draft", "draft", "plain", "false"), tied.template.single { it.key == "draft" })
    }

    @Test fun skippedNonDefaultWildcardFolderKeepsItsFilenameEvidence() {
        val tree = FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a.md" to post("A", "2026-01-02"),
            "src/content/notes/a/index.md" to "")
        val profile = SiteLearn.learn(SiteDetect.detect(tree.paths), tree.entries) { path ->
            if (path.endsWith("index.md")) null else tree.read(path)
        }
        val notes = profile.folder("src/content/notes")
        assertEquals("src/content/blog", profile.defaultFolder)
        assertFalse(notes.detected)
        assertTrue(notes.bundle)
        assertEquals("{slug}/index.md", notes.fileName)
    }

    @Test fun plainYamlStringsVoteWithQuotedStringsOfTheSameValue() {
        for (word in listOf("review", "pre-review", "writer's", "tRuE", "2026-01-30 travel notes")) {
            val votes = List(3) { word } + List(3) { "\"$word\"" } + List(4) { "'ready'" }
            val field = folderWithLiterals("draft", votes).template.single { it.key == "draft" }
            assertEquals(Field("draft", "draft", "single", word), field)
        }
        val numeric = folderWithLiterals("draft", listOf("42", "42", "'42'", "'ready'", "'ready'", "'ready'"))
        assertEquals(Field("draft", "draft", "single", "ready"), numeric.template.single { it.key == "draft" })
    }

    @Test fun yamlTimestampVotesStaySeparateFromTheSameQuotedText() {
        for (timestamp in listOf("2026-01-30\t12:34:56Z", "2026-01-30T12:3:4Z", "2026-01-30 1:02:03 +00:30")) {
            val votes = List(3) { timestamp } + List(3) { "'$timestamp'" } + List(4) { "\"ready\"" }
            val field = folderWithLiterals("draft", votes).template.single { it.key == "draft" }
            assertEquals(timestamp, Field("draft", "draft", "double", "ready"), field)
        }
    }

    @Test fun stringOnlyTomlDatesUseTheWinningFormatsOwnQuotes() {
        val dates = listOf("'1 January 2026'", "'1 February 2026'", "'1 March 2026'",
            "\"2025-01-01\"", "\"2025-01-02\"", "\"2 Feb 2025\"", "\"3 Feb 2025\"")
        val posts = dates.mapIndexed { i, date -> "content/blog/p$i.md" to "+++\ntitle = 'Post'\ndate = $date\n+++\n" }
        val folder = learn(FixtureTree.of("config.toml" to "", "templates/index.html" to "", *posts.toTypedArray())).folder("content/blog")
        assertEquals("single d-mmmm-yyyy", folder.template.single { it.kind == "date" }.style)
    }

    @Test fun constantsCompareTheirDecodedValueAndLearnedQuoteStyle() {
        val mixed = folderWithLiterals("author", listOf("'Ola'", ">-\n  Ola", "|-\n  Ola"))
        assertEquals(Field("author", "constant", "single", "Ola"), mixed.template.single { it.key == "author" })
        for (different in listOf("Ola", "\"Ola\"", "'Anna'", "|\n  Ola")) {
            val folder = folderWithLiterals("author", listOf("'Ola'", ">-\n  Ola", different))
            assertFalse(different, folder.template.any { it.key == "author" })
        }
    }

    @Test fun tomlDateVotesChooseAQuoteWhenTheWinningFormatRequiresAString() {
        for ((format, older) in listOf(
            "d-mmmm-yyyy" to listOf("'1 January 2026'", "\"1 December 2025\""),
            "d-mmm-yyyy" to listOf("'1 Jan 2026'", "\"1 Dec 2025\""),
            "ymd-hms-offset" to listOf("'2026-01-01 03:04:05 +0000'", "\"2025-12-01 03:04:05 +0000\""),
        )) {
            val dates = listOf("2026-01-02") + older
            val posts = dates.mapIndexed { i, date -> "content/blog/p$i.md" to "+++\ntitle = 'Post'\ndate = $date\n+++\n" }
            val folder = learn(FixtureTree.of("config.toml" to "", "templates/index.html" to "", *posts.toTypedArray())).folder("content/blog")
            assertEquals(Field("date", "date", "single $format"), folder.template.single { it.kind == "date" })
        }
    }

    @Test fun oneTimedPostKeepsTheTimeInNewPosts() {
        fun style(vararg dates: String) = learn(FixtureTree.of("astro.config.mjs" to "", *dates.mapIndexed { i, date ->
            "src/content/blog/p$i.md" to "---\ntitle: Post\npubDate: $date\n---\n"
        }.toTypedArray())).folder("src/content/blog").template.single { it.kind == "date" }.style

        assertEquals("double iso-millis-z", style("25 May 2026", "\"4 May 2026\"", "30 January 2026", "2026-01-02",
            "\"2024-07-12T22:17:09.476Z\""))
        assertEquals("plain d-mmm-yyyy", style("25 May 2026", "4 May 2026", "\"30 January 2026\""))
    }

    @Test fun aSavedProfileGainsTheTimeOnlyWhereItsOwnPostsHaveOne() {
        fun folder(path: String, style: String, format: String = "yaml") = learn(FixtureTree.of("a.md" to post("A", "2026-01-02")))
            .folder("").copy(path = path, format = format, template = listOf(Field("title", "title", "plain"), Field("date", "date", style)))
        val timed = "2024-07-12T22:17:09.476Z"
        val jekyll = "2024-07-12 22:17:09 +0200"
        val saved = SiteProfile("plain", listOf(folder("a", "double d-mmm-yyyy"), folder("a/days", "double d-mmm-yyyy"),
            folder("english", "plain d-mmmm-yyyy"), folder("native", "plain date"), folder("toml", "plain date", "toml"),
            folder("chosen", "single iso-offset"), folder("busy", "plain date"), folder("a/hidden", "plain date").copy(listed = false)),
            "a", MediaRule("", "", "slug-n"), null, null).let { profile ->
                // The second date is always a day. Only the first one is known from the posts on the phone.
                profile.copy(folders = profile.folders.map { it.copy(template = it.template + Field("publishDate", "date", "plain date")) })
            }
        val dates = listOf("a/new.md" to "25 May 2026", "a/old.md" to timed, "a/days/x.md" to "2 Apr 2026", "a/days/y.md" to "soon",
            "english/x.md" to timed, "native/x.md" to timed, "toml/x.md" to jekyll, "chosen/x.md" to timed) +
            // Setup reads 20 posts, dated in this field or not. An older one must not change what it learned. An unlisted folder's posts are its parent's.
            List(20) { "busy/$it.md" to if (it < 12) "2026-01-02" else "" } + ("busy/old.md" to timed) + ("a/hidden/index.md" to timed)
        var reads = 0
        val counted = object : AbstractList<Pair<String, String>>() {
            override val size get() = dates.size
            override fun get(index: Int): Pair<String, String> {
                reads++
                return dates[index]
            }
        }

        val upgraded = SiteLearn.withPostTimes(saved, counted)
        assertEquals("Read each date once, not once per folder", dates.size, reads)
        assertEquals(listOf("double iso-millis-z", "double d-mmm-yyyy", "double iso-millis-z", "plain iso-millis-z",
            "double ymd-hms-offset", "single iso-offset", "plain date", "plain date"), upgraded.folders.map { it.template[1].style })
        for (other in listOf(0, 2)) assertEquals(saved.folders.map { it.template[other] }, upgraded.folders.map { it.template[other] })
        assertEquals(upgraded, SiteLearn.withPostTimes(upgraded, dates))
        assertEquals(saved, SiteLearn.withPostTimes(saved, emptyList()))
    }

    @Test fun plainDiscoveryDoesNotScanTheTreeOncePerMediaDirectory() {
        fun entry(path: String, mode: Int = 0x81a4) = TreeEntry(path, "0".repeat(40), mode)
        val files = (1..1000).map { entry("images/$it/photo.webp") } + listOf(
            entry("root.md"), entry("posts/a/index.mdx", 0x81ed), entry("posts/a/index.mdx"),
            entry("posts/_index.md"), entry("links/skip.md", 0xa000), entry("mods/skip.md", 0xe000),
        )
        var visits = 0
        val measured = object : AbstractList<TreeEntry>() {
            override val size get() = files.size
            override fun get(index: Int): TreeEntry {
                visits++
                return files[index]
            }
        }
        val reads = mutableListOf<String>()
        val profile = SiteLearn.learn(Presets.all.single { it.generator == "plain" }, measured) {
            reads.add(it)
            "---\ntitle: Post\n---\n".toByteArray()
        }
        assertEquals(listOf("", "posts", "posts/a"), profile.folders.map { it.path })
        assertEquals(listOf("posts/a/index.mdx", "root.md"), reads.sorted())
        assertTrue("visited $visits entries for a tree of ${files.size}", visits <= files.size * 5)
    }

    // Review Focus 4
    @Test fun astroWorkedExample() {
        val p = learn(FixtureTree.resource("sites/astro"))
        assertEquals("astro", p.generator)
        assertEquals(listOf("src/content/pleroma", "src/content/post", "src/content/tag"), p.folders.map { it.path })
        assertEquals(listOf(true, true, false), p.folders.map { it.listed }); assertEquals(listOf(true, true, false), p.folders.map { it.detected })
        assertEquals("src/content/post", p.defaultFolder)
        assertNull(p.siteUrl)
        assertEquals("/blog/{slug}/", p.permalink)
        val post = p.folder("src/content/post")
        assertEquals(listOf(Field("title", "title", "double"), Field("description", "description", "double"),
            Field("publishDate", "date", "double iso-millis-z"), Field("tags", "tags", "inline double"),
            Field("author", "constant", "double", "Ola"), Field("language", "language", "double")), post.template)
        assertNull(post.draft); assertEquals(60, post.titleLimit)
        assertEquals("language", post.languageKey); assertEquals(listOf("en", "pl"), post.languages); assertTrue(post.languageAsTag)
        assertEquals("{slug}.md", post.fileName); assertFalse(post.bundle); assertEquals("yaml", post.format)
        val notes = p.folder("src/content/pleroma")
        assertEquals(listOf(Field("title", "title", "plain"), Field("description", "description", "single"),
            Field("publishDate", "date", "single iso-millis-z"), Field("language", "language", "plain"),
            Field("tags", "tags", "block plain"), Field("draft", "draft", "plain", "false"), Field("author", "constant", "plain", "Ola")), notes.template)
        assertNull(notes.draft); assertEquals(60, notes.titleLimit)   // rule (b): no note is hidden, so no Draft unless the user's switch says so
        assertEquals(listOf("pl", "en"), notes.languages); assertTrue(notes.languageAsTag)
        assertFalse(notes.template.any { it.key == "sourceUrl" })
        val tag = p.folder("src/content/tag"); assertNull(tag.draft); assertEquals(emptyList<String>(), tag.languages)
    }

    @Test fun onlyTheTwentyNewestTeachTheTemplate() {
        assertEquals(listOf("title"), PostKeys.TITLE)
        assertEquals(listOf("date", "publishDate", "pubDate", "publish_date"), PostKeys.DATE)
        assertEquals(listOf("tags", "taxonomies.tags"), PostKeys.TAGS)
        assertEquals(listOf("language", "lang", "locale"), PostKeys.LANGUAGE)
        val old = (1..5).map { "src/content/blog/old-$it.md" to "---\ntitle: \"Old $it\"\ndate: \"2019-01-0$it\"\ndraft: true\n---\n\nx\n" }
        val new = (10..29).map { "src/content/blog/new-$it.md" to "---\ntitle: \"New $it\"\npubDate: \"2026-01-${it}T10:00:00Z\"\n---\n\nx\n" }
        val f = learn(FixtureTree.of("astro.config.mjs" to "", *(old + new).toTypedArray())).folder("src/content/blog")
        assertEquals(listOf("title", "pubDate"), f.template.map { it.key }); assertEquals("double iso-z", f.template[1].style)
        assertNull(f.draft) // Only posts outside the sample carry evidence for a draft rule.
    }

    @Test fun emptySiteUsesThePresetAlone() {
        val p = learn(FixtureTree.of("astro.config.mjs" to "export default {};\n"))
        assertEquals("src/content/blog", p.defaultFolder)
        assertEquals(Presets.all.first { it.generator == "astro" }.template, p.folder("src/content/blog").template)
        assertTrue(p.folder("src/content/blog").listed)
    }

    @Test fun datedNamesAndBundlesAreLearned() {
        val dated = learn(FixtureTree.of("astro.config.mjs" to "", "src/content/blog/2026-01-02-a.md" to "---\ntitle: a\ndate: 2026-01-02\n---\n",
            "src/content/blog/2026-01-03-b.md" to "---\ntitle: b\ndate: 2026-01-03\n---\n")).folder("src/content/blog")
        assertEquals("{yyyy}-{mm}-{dd}-{slug}.md", dated.fileName)
        val bundles = learn(FixtureTree.of("hugo.toml" to "", "content/posts/a/index.md" to "---\ntitle: a\ndate: 2026-01-02\n---\n",
            "content/posts/b/index.md" to "---\ntitle: b\ndate: 2026-01-03\n---\n", "content/posts/_index.md" to "---\ntitle: Posts\n---\n")).folder("content/posts")
        assertEquals("{slug}/index.md", bundles.fileName); assertTrue(bundles.bundle); assertEquals(DraftRule("draft", "true", "false"), bundles.draft)
        assertFalse(bundles.template.any { it.kind == "draft" })   // the native rule holds although no post shows the key
    }

    private fun post(title: String, date: String, extra: String = "") = "---\ntitle: \"$title\"\n${extra}pubDate: \"$date\"\n---\n\nx\n"

    // Review Focus 4
    @Test fun postsTheFilterLeftOutAreSkipped() {
        val t = FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a.md" to post("A", "2026-01-02T10:00:00Z"),
            "src/content/blog/big.md" to "", "src/content/blog/big.mdx" to "", "src/content/blog/gone.md" to "")
        val reads = mutableListOf<String>()
        val p = SiteLearn.learn(SiteDetect.detect(t.paths), t.entries) { path -> reads += path
            when { "big" in path -> throw GitError.NotLocal(path); "gone" in path -> null; else -> t.read(path) } }
        val f = p.folder("src/content/blog")
        assertTrue(f.detected); assertEquals(listOf("title", "pubDate"), f.template.map { it.key })
        assertEquals(t.paths - "astro.config.mjs", reads.toSet())
        assertEquals(reads.distinct(), reads)   // each file is asked for once; nothing is retried or fetched

        val overlap = FixtureTree.of("posts/a/index.mdx" to "", "posts/b.md" to "not a header")
        val overlappingReads = mutableListOf<String>()
        SiteLearn.learn(SiteDetect.detect(overlap.paths), overlap.entries) { path ->
            overlappingReads += path
            if (path.endsWith("index.mdx")) throw GitError.NotLocal(path)
            overlap.read(path)
        }
        assertEquals(overlap.paths.sorted(), overlappingReads.sorted())

        val invalidUtf8 = byteArrayOf(0xC3.toByte(), 0x28)
        val broken = FixtureTree(t.files.filterKeys { it == "astro.config.mjs" || it.endsWith("/a.md") } + mapOf(
            "src/content/blog/broken.md" to invalidUtf8,
            "src/content/blog/also-broken.md" to invalidUtf8,
        ))
        val withInvalidUtf8 = learn(broken)
        assertFalse(withInvalidUtf8.folder("src/content/blog").detected) // Invalid UTF-8 was read, not skipped.
    }

    @Test fun constantsNeedEvidenceAndNeverCopyIdentifiers() {
        val one = learn(FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a.md" to
            post("A", "2026-01-02T10:00:00Z", "author: \"Ola\"\nslug: \"a\"\nsourceUrl: \"https://social.example.org/1\"\n"))).folder("src/content/blog")
        assertEquals(listOf("title", "pubDate"), one.template.map { it.key })
        val identifiers = listOf("ID", "UUID", "GUID", "slug", "URL", "URI", "Permalink", "Canonical", "Aliases", "source",
            "legacy-ID", "post_id", "import-Url", "import_url", "network-URI", "network_uri", "sourceUrl", "postId", "canonicalURL",
            "sourceURI", "externalID", "targetUri").joinToString("") { "$it: 'fixed'\n" }
        val many = (1..20).map { i -> "src/content/blog/p$i.md" to post("P$i", "2026-01-${(i + 9)}T10:00:00Z",
            (if (i == 20) "" else "description: \"D$i\"\n") + "author: \"Ola\"\n" + identifiers) }
        val f = learn(FixtureTree.of("astro.config.mjs" to "", *many.toTypedArray())).folder("src/content/blog")
        assertEquals(listOf(Field("title", "title", "double"), Field("description", "description", "double"),
            Field("author", "constant", "double", "Ola"), Field("pubDate", "date", "double iso-z")), f.template)
    }

    @Test fun tiesGoToTheNewestPost() {
        val f = learn(FixtureTree.of("astro.config.mjs" to "",
            "src/content/blog/new.md" to "---\ntitle: 'B'\npubDate: 2026-01-05T10:00:00Z\n---\n",
            "src/content/blog/old.md" to "---\ntitle: \"A\"\npubDate: \"2026-01-04\"\n---\n")).folder("src/content/blog")
        assertEquals(listOf(Field("title", "title", "single"), Field("pubDate", "date", "plain iso-z")), f.template)

        val formatsTie = FixtureTree.of(
            "notes/z.md" to "---\ntitle: Z\ndate: 2026-01-05\n---\n",
            "notes/a.md" to "+++\ntitle = 'A'\ndate = 2026-01-05\n+++\n",
        )
        assertEquals("toml", learn(formatsTie).folder("notes").format) // Equal dates are ordered by path.
    }

    @Test fun naturallyEllipsizedTitleSetsNoLimit() {
        val f = learn(FixtureTree.of("astro.config.mjs" to "",
            "src/content/blog/a.md" to post("Wait for it, the best part comes at the end...", "2026-01-05T10:00:00Z"),
            "src/content/blog/b.md" to post("A much longer handwritten title that runs on for quite a while", "2026-01-04T10:00:00Z"))).folder("src/content/blog")
        assertNull(f.titleLimit)
    }

    @Test fun jekyllDatesAndFolderEligibility() {
        val j = learn(FixtureTree.of("_config.yml" to "", "_posts/2026-01-30-walk.md" to "---\ntitle: \"Walk\"\ndate: 2026-01-30 10:00:00 +0100\n---\n",
            "_posts/2026-01-31-undated.md" to "---\ntitle: \"Undated\"\n---\n"))
        val posts = j.folder("_posts")
        assertTrue(posts.detected); assertEquals("_posts", j.defaultFolder); assertEquals(1, j.folders.size)
        assertEquals(Field("date", "date", "plain ymd-hms-offset"), posts.template.first { it.kind == "date" })
        assertEquals(DraftRule("published", "false", "true"), posts.draft); assertEquals("{yyyy}-{mm}-{dd}-{slug}.md", posts.fileName)
        val undated = learn(FixtureTree.of("_config.yml" to "", "_posts/notes.md" to "---\ntitle: \"Notes\"\n---\n")).folder("_posts")
        assertTrue(undated.detected)                                   // named literally by the preset, has front matter
        val astro = learn(FixtureTree.of("astro.config.mjs" to "", "src/content/blog/x.md" to "---\ntitle: \"X\"\n---\n"))
        assertEquals(1, astro.folders.count { it.path == "src/content/blog" })   // the undated candidate becomes the default, not a second entry
        assertTrue(astro.folder("src/content/blog").listed); assertFalse(astro.folder("src/content/blog").detected)
    }

    @Test fun emptyAndPlainSites() {
        val zola = learn(FixtureTree.of("config.toml" to "", "content/.keep" to "", "templates/index.html" to ""))
        assertEquals("toml", zola.folder(zola.defaultFolder).format)
        val plain = learn(FixtureTree.of("notes/a.md" to "---\ntitle: a\n---\n", "README.md" to "Just text\n"))
        assertEquals("plain", plain.generator); assertTrue(plain.folder("notes").detected); assertEquals("notes", plain.defaultFolder)
        val none = learn(FixtureTree.of("README.md" to "Just text\n", "docs/guide.md" to "No front matter.\n"))
        assertTrue(none.folders.none { it.detected }); assertEquals("posts", none.defaultFolder); assertTrue(none.folder("posts").listed); assertEquals("yaml", none.folder("posts").format)
        assertEquals(MediaRule("", "", "slug-n"), none.media)            // nothing to learn from: asked in "Where posts go"
        val minority = learn(FixtureTree.of("notes/post.md" to "---\ntitle: a\n---\n", "notes/README.md" to "Read me.\n",
            "notes/LICENSE.md" to "Text.\n", "root.md" to "---\ntitle: r\n---\n"))
        assertTrue(minority.folder("notes").detected); assertTrue(minority.folder("").detected)   // one post beside documents; the root is a folder
        assertEquals("notes", minority.defaultFolder)
        val skipped = TreeEntry("notes/big.md", "0".repeat(40), 0x81A4)
        assertFalse(SiteLearn.learn(SiteDetect.detect(setOf(skipped.path)), listOf(skipped)) { throw GitError.NotLocal(it) }.folder("notes").detected)
        val jekyll = listOf(TreeEntry("_config.yml", "0".repeat(40), 0x81A4), TreeEntry("_posts/2026-01-01-big.md", "0".repeat(40), 0x81A4))
        assertTrue(SiteLearn.learn(SiteDetect.detect(jekyll.map { it.path }.toSet()), jekyll) { throw GitError.NotLocal(it) }.folder("_posts").detected)
    }

    @Test fun nativeDraftRuleWinsOverCompetingSampledKeys() {
        val jekyll = learn(FixtureTree.of("_config.yml" to "",
            "_posts/2026-01-30-a.md" to "---\ntitle: \"A\"\ndate: 2026-01-30 10:00:00 +0100\ndraft: true\n---\n",
            "_posts/2026-01-31-b.md" to "---\ntitle: \"B\"\ndate: 2026-01-31 10:00:00 +0100\ndraft: true\n---\n")).folder("_posts")
        assertEquals(DraftRule("published", "false", "true"), jekyll.draft); assertFalse(jekyll.template.any { it.key == "draft" })
        val hugo = learn(FixtureTree.of("hugo.toml" to "",
            "content/posts/a.md" to "---\ntitle: \"A\"\ndate: 2026-01-02T10:00:00+01:00\npublished: false\n---\n",
            "content/posts/b.md" to "---\ntitle: \"B\"\ndate: 2026-01-03T10:00:00+01:00\npublished: false\n---\n")).folder("content/posts")
        assertEquals(DraftRule("draft", "true", "false"), hugo.draft); assertFalse(hugo.template.any { it.key == "published" })
        val astro = learn(FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a.md" to post("A", "2026-01-02T10:00:00Z", "draft: \"true\"\n"),
            "src/content/blog/b.md" to post("B", "2026-01-03T10:00:00Z", "draft: \"false\"\n"))).folder("src/content/blog")
        assertNull(astro.draft)                                          // a quoted "true" is a string, not the boolean a site hides by
        assertEquals(Field("draft", "draft", "double", "false"), astro.template.first { it.key == "draft" })
    }

    @Test fun formatsDoNotMixAndConstantsKeepTheirType() {
        val f = learn(FixtureTree.MIXED_FORMATS).folder("content/posts")
        assertEquals("toml", f.format)
        assertEquals(listOf(Field("title", "title", "double"), Field("date", "date", "plain iso-offset"),
            Field("featured", "constant", "plain", "false"), Field("tags", "tags", "inline double")), f.template)
    }

    // Contract addition 9 (a): the native rule does not depend on detection, so a folder picked by hand later has it
    @Test fun nativeRuleHoldsInAnUndetectedFolder() {
        val p = learn(FixtureTree.of("hugo.toml" to "", "content/posts/a.md" to "---\ntitle: \"A\"\ndate: 2026-01-02T10:00:00+01:00\n---\n\nx\n",
            "content/notes/n.md" to "---\ntitle: \"N\"\n---\n\nx\n", "content/notes/m.md" to "---\ntitle: \"M\"\n---\n\nx\n"))
        val notes = p.folder("content/notes")
        assertFalse(notes.detected); assertFalse(notes.listed); assertEquals(DraftRule("draft", "true", "false"), notes.draft)
        val astro = learn(FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a.md" to post("A", "2026-01-02T10:00:00Z"),
            "src/content/tag/t.md" to "---\ntitle: T\n---\n"))
        assertNull(astro.folder("src/content/tag").draft)                // astro has no native rule
        assertEquals("yaml", notes.format)                               // an undetected hugo folder never gets the preset's "learned"
    }

    // Contract addition 9 (b): one hidden post is enough, although the key is too rare for the template
    @Test fun oneHiddenPostOffersDraft() {
        val f = learn(FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a.md" to post("A", "2026-01-02T10:00:00Z", "draft: true\n"),
            "src/content/blog/b.md" to post("B", "2026-01-03T10:00:00Z"), "src/content/blog/c.md" to post("C", "2026-01-04T10:00:00Z"))).folder("src/content/blog")
        assertEquals(DraftRule("draft", "true", "false"), f.draft); assertFalse(f.template.any { it.key == "draft" })
        // R4-7: the sampled rule does not depend on detection; an undated folder under src/content/* is read but not detected
        val p = learn(FixtureTree.of("astro.config.mjs" to "", "src/content/blog/a.md" to post("A", "2026-01-02T10:00:00Z"),
            "src/content/notes/a.md" to "---\ntitle: X\ndraft: true\n---\n\nx\n", "src/content/quoted/a.md" to "---\ntitle: X\ndraft: \"true\"\n---\n\nx\n"))
        val notes = p.folder("src/content/notes")
        assertFalse(notes.detected); assertFalse(notes.listed); assertEquals(DraftRule("draft", "true", "false"), notes.draft); assertFalse(notes.draftSwitch)
        assertNull(p.folder("src/content/quoted").draft)                 // a quoted "true" is still no rule
        val both = learn(FixtureTree.of("astro.config.mjs" to "",
            "src/content/blog/a.md" to post("A", "2026-02-01", "published: FALSE\ndraft: \"true\"\n"),
            "src/content/notes/a.md" to post("B", "2026-02-01", "published: false\ndraft: TRUE\n"),
            "src/content/quoted/a.md" to post("C", "2026-02-01", "published: \"false\"\n"),
            "src/content/toml/a.md" to "+++\ntitle = 'T'\ndate = 2026-02-01\ndraft = true\n+++\n",
        ))
        assertEquals(DraftRule("published", "false", "true"), both.folder("src/content/blog").draft)
        assertEquals(DraftRule("draft", "true", "false"), both.folder("src/content/notes").draft)
        assertEquals(Field("published", "draft", "plain", "FALSE"), both.folder("src/content/blog").template.first { it.key == "published" })
        assertNull(both.folder("src/content/quoted").draft)
        assertNull(both.folder("src/content/toml").draft)
        // Home's Draft chip and the switch read only Folder.draft: Task 17's listedFoldersParsedNewestFirst (a notes folder with this rule shows its hidden post as draft)
        // and Task 20a's aRuleTheSiteGivesIsNeverSwitched (a sampled rule offers no switch) cover this folder's chip and its missing switch
    }

    // Spec 6.3 gives astro, jekyll and zola one front matter format: posts of another format never vote
    @Test fun fixedFormatIgnoresAnIncompatibleMajority() {
        val toml = (1..3).map { i -> "_posts/2026-01-1$i-t$i.md" to "+++\ntitle = \"T$i\"\ndate = 2026-01-1${i}T10:00:00+01:00\n+++\n\nx\n" }
        val mixed = learn(FixtureTree.of("_config.yml" to "", *toml.toTypedArray(),
            "_posts/2026-01-01-y.md" to "---\ntitle: 'Y'\ndate: 2026-01-01 10:00:00 +0100\n---\n\nx\n")).folder("_posts")
        assertEquals("yaml", mixed.format)
        assertEquals(listOf(Field("title", "title", "single"), Field("date", "date", "plain ymd-hms-offset")), mixed.template)
        val onlyToml = learn(FixtureTree.of("_config.yml" to "", *toml.toTypedArray())).folder("_posts")
        assertEquals("yaml", onlyToml.format); assertEquals(Presets.all.first { it.generator == "jekyll" }.template, onlyToml.template)
        assertEquals(DraftRule("published", "false", "true"), onlyToml.draft)
    }
}
