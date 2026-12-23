package pl.rycerz.wpisnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile
import java.io.File
import java.time.Instant

class PostCacheTest {
    @get:Rule val tmp = TemporaryFolder()
    private class FakePublisher(val files: MutableMap<String, String>) : Publisher {
        var reads = 0
        override fun list(prefix: String) = files.filterKeys { it.startsWith(prefix) }.map { TreeEntry(it.key, Publishers.blobId(it.value.toByteArray()), 0x81A4) }
        override fun read(path: String): ByteArray? { reads++; return files[path]?.toByteArray() }
        // an accidental network or write call fails with its own name, never a generic TODO
        override fun check(): CheckResult = error("unexpected call: check"); override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult = error("unexpected call: sync")
        override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")
        override fun publish(changes: List<Change>, author: Identity): PublishResult = error("unexpected call: publish"); override fun close() {}
    }
    private fun folder(path: String, listed: Boolean = true, draft: DraftRule? = null) =
        Folder(path, listed, "yaml", emptyList(), "{slug}.md", false, null, draft, "language", listOf("pl"), true)
    private val profile = SiteProfile("astro", listOf(folder("src/content/notes", draft = DraftRule("draft", "true", "false")), folder("src/content/post"),
        folder("src/content/tag", listed = false)), "src/content/post", MediaRule("public/media", "/media", "sha256-sharded"), null, null)
    private fun post(title: String, date: String, extra: String = "", body: String = "Tekst.") = "---\ntitle: \"$title\"\npublishDate: \"$date\"\n$extra---\n\n$body\n"
    private val files = mutableMapOf(
        "src/content/post/a.md" to post("Źródło pod lasem", "2025-11-13T17:02:41.512Z", "tags: [\"spacery\", \"pl\"]\nlanguage: pl\n", "Woda spod kamienia. ![a](/media/a.webp) ![b](/media/b.webp)"),
        "src/content/post/b.md" to post("Ferry day", "2 Apr 2026", "language: en\n"),
        "src/content/post/c.mdx" to post("Old one", "2020-03-23"),
        "src/content/post/raw.md" to "No front matter here, just words.\n",
        "src/content/post/image.webp" to "x",
        "src/content/notes/n.md" to post("Rain again, the third day in a row, and the awning finall...", "2025-12-01", "draft: true\n", "Rain again, the third day in a row."),
        "src/content/tag/t.md" to "---\ntitle: Travel\n---\n")
    private val pub = FakePublisher(files)

    @Test fun publicLinksKeepTheSourceOffsetAndOverridesThroughAColdCache() {
        val path = "src/content/post/a.md"
        val file = File(tmp.root, "links.json")
        val setup = profile.copy(siteUrl = "https://example.org/", permalink = "/{year}/{month}/{slug}/")
        val cache = PostCache(file)
        fun check(extra: String, link: String?) {
            files[path] = post("Not the slug", "2026-01-01T00:01:00+14:00", extra)
            val row = cache.update(pub, setup).single { it.path == path }
            assertEquals(link, row.publicAddress(setup))
            val saved = PostCache(file).posts().single { it.path == path }
            assertEquals(link, saved.publicAddress(setup))
        }
        check("", "https://example.org/2026/01/a/")
        check("slug: pier\n", "https://example.org/2026/01/pier/")
        check("slug: pier\nurl: /water/\n", "https://example.org/water/")
        check("permalink: /other/\n", "https://example.org/other/")
        check("permalink: /other/\nurl: /different/\n", null)
        check("slug: [bad]\n", null)
        check("url: https://other.example/test\n", null)
    }

    @Test fun categorizedPostsDoNotGuessTheDefaultJekyllAddress() {
        val file = File(tmp.root, "categories.json")
        val setup = profile.copy(generator = "jekyll", siteUrl = "https://example.org/", permalink = "/{year}/{month}/{slug}/")
        val path = "src/content/post/2026-02-01-bay.md"
        for (field in listOf("category: coast", "categories: [sea, coast]")) {
            files[path] = post("Ferry", "2026-02-01", field + "\n")
            PostCache(file).update(pub, setup)
            assertNull(PostCache(file).posts().single { it.path == path }.publicAddress(setup))
            files[path] = post("Ferry", "2026-02-01", field + "\npermalink: /pier/\n")
            assertEquals("https://example.org/pier/", PostCache(file).update(pub, setup)
                .single { it.path == path }.publicAddress(setup))
        }
    }

    @Test fun aCacheFromBeforePublicLinksRecoversTheSourceDateWithoutFetching() {
        val path = "src/content/post/link.md"
        val file = File(tmp.root, "old-cache.json")
        val setup = profile.copy(siteUrl = "https://example.org/", permalink = "/{year}/{month}/{slug}/")
        val one = FakePublisher(mutableMapOf(path to post("Arrival", "2026-01-01T00:01:00+14:00", "slug: ship\n")))
        PostCache(file).update(one, setup)
        val oldJson = file.readText().replace(Regex(""",\"link\":\{[^}]*}"""), "")
        assertFalse(oldJson.contains("\"link\":"))
        file.writeText(oldJson)
        val old = PostCache(file)
        assertNull(old.posts().single().publicAddress(setup))
        val row = old.update(one, setup).single()
        assertEquals(1, one.reads)
        assertEquals("https://example.org/2026/01/ship/", row.publicAddress(setup))
        assertNull(row.copy(draft = true).publicAddress(setup))
        assertNull(row.copy(downloaded = false).publicAddress(setup))
    }

    @Test fun aCoverPrecedesTheFirstUsableInlinePhotosFromTheCurrentTree() {
        val source = "src/content/notes/trip.md"
        val body = """
            ![](https://example.org/outside.jpg) ![](/media/../bad.jpg) ![](/media/missing.jpg)
            ![](/media/link.jpg) ![](/media/first.HEIC) ![](/media/next.jpg) ![](/media/last.png)
        """.trimIndent()
        val paths = mutableMapOf(source to post("Trip", "2026-01-02", "cover: /media/main.jpg\n", body))
        for (name in listOf("link.jpg", "first.HEIC", "next.jpg", "last.png", "main.jpg")) paths["public/media/$name"] = name
        val files = FakePublisher(paths)
        val sourceTree = object : Publisher by files {
            override fun list(prefix: String) = files.list(prefix).map {
                if (it.path.endsWith("link.jpg")) it.copy(mode = 0xa000) else it
            }
        }
        val disk = File(tmp.root, "post-images.json")
        val cache = PostCache(disk)
        val row = cache.update(sourceTree, profile).single()
        assertEquals("public/media/main.jpg", row.cover?.path)
        assertEquals(listOf("first.HEIC", "next.jpg", "last.png"), row.images.map { it.path.substringAfterLast('/') })
        assertEquals(row, PostCache(disk).posts().single())
        paths.remove("public/media/main.jpg")
        paths["public/media/first.HEIC"] = "new image"
        val changed = cache.update(sourceTree, profile).single()
        assertNull(changed.cover)
        assertEquals(Publishers.blobId("new image".toByteArray()), changed.images.first().blobId)
        assertEquals(1, files.reads)
    }

    @Test fun onlyTheDeliveredPostAndImagePairKeepsAPreviewAfterRestart() {
        val disk = File(tmp.root, "local.json")
        val path = "src/content/post/a.md"
        val copy = "src/content/post/other.md"
        files[copy] = files.getValue(path)
        val image = "public/media/a.webp"
        files[image] = "photo"
        val photo = LocalPhotoRef(image, Publishers.blobId("photo".toByteArray()), "a".repeat(64))
        val blob = Publishers.blobId(files.getValue(path).toByteArray())
        val delivered = mapOf((path to blob) to photo)
        val saved = mutableListOf<String>()
        val cache = PostCache(disk) { saved += it.sha256 }
        fun List<PostMeta>.preview() = filter { it.thumbnail != null }.map { it.path }
        assertTrue(cache.update(pub, profile).preview().isEmpty())
        val reads = pub.reads
        assertEquals(listOf(path), cache.update(pub, profile, delivered).preview())
        assertEquals(listOf(photo.sha256), saved)
        val again = PostCache(disk)
        assertEquals(listOf(path), again.posts().preview())
        assertEquals(listOf(path), again.update(pub, profile).preview())
        // A fresh filtered checkout can omit Markdown already sent by this phone.
        val next = File(tmp.root, "rebuilt.json")
        val filtered = object : Publisher by pub {
            override fun read(path: String): ByteArray? = null
        }
        again.reproject(next, filtered, profile)
        assertEquals(again.posts(), PostCache(next).posts())
        assertEquals(reads, pub.reads)
        files[image] = "changed"
        assertTrue(again.update(pub, profile).preview().isEmpty())
        assertEquals(reads, pub.reads)
        files[image] = "photo"
        assertEquals(listOf(path), again.update(pub, profile, delivered).preview())
        files[path] = files.getValue(path) + "Edited"
        assertTrue(again.update(pub, profile, delivered).preview().isEmpty())
        assertTrue(PostCache(disk).posts().preview().isEmpty())
    }

    @Test fun unrepresentableDatesLeaveOnlyTheirOwnRowsUndated() {
        val publisher = FakePublisher(mutableMapOf(
            "src/content/post/a.md" to post("Past", "-300000000-01-01"),
            "src/content/post/b.md" to post("Future", "+300000000-01-01"),
            "src/content/post/c.md" to post("Current", "2026-01-01"),
        ))
        val file = File(tmp.root, "dates.json")
        val rows = PostCache(file).update(publisher, profile)
        assertEquals(listOf("Current", "Past", "Future"), rows.map { it.title })
        assertEquals(listOf(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(), null, null), rows.map { it.date })
        assertEquals(rows, PostCache(file).posts())
    }

    @Test fun changedPathDuringReadKeepsTheLastCompleteSnapshot() {
        val path = "src/content/post/a.md"
        val stable = FakePublisher(mutableMapOf(path to post("Original", "2026-01-01")))
        val file = File(tmp.root, "raced.json")
        val cache = PostCache(file)
        val before = cache.update(stable, profile)
        val saved = file.readBytes()
        stable.files[path] = post("Listed", "2026-01-02")
        val raced = object : Publisher by stable {
            override fun read(path: String) = post("Other blob", "2026-01-03").toByteArray()
        }
        assertEquals(before, cache.update(raced, profile))
        assertEquals(before, cache.posts())
        assertTrue(saved.contentEquals(file.readBytes()))
        val reopened = PostCache(file)
        assertEquals(before, reopened.posts())
        assertEquals("Listed", reopened.update(stable, profile).single().title)
        assertEquals(2, stable.reads)
    }

    @Test fun listedFoldersParsedNewestFirst() {
        val posts = PostCache(File(tmp.root, "c.json")).update(pub, profile)
        assertEquals(listOf("src/content/post/b.md", "src/content/notes/n.md", "src/content/post/a.md", "src/content/post/c.mdx", "src/content/post/raw.md"), posts.map { it.path })
        val a = posts.first { it.path.endsWith("a.md") }
        assertEquals(2, a.photos); assertEquals("pl", a.language); assertEquals(listOf("spacery", "pl"), a.tags); assertFalse(a.draft)
        val n = posts.first { it.path.endsWith("n.md") }; assertTrue(n.draft)
        assertEquals("Rain again, the third day in a row, and the awning finall...", n.headline())
        assertEquals(n.title, n.rowText())
        assertEquals("Rain again, the third day in a row.", n.excerpt())
        val raw = posts.last(); assertNull(raw.title); assertNull(raw.date); assertEquals("No front matter here, just words.", raw.rowText())
        assertEquals("No front matter here, just words", raw.headline())
        assertEquals("Źródło pod lasem", a.rowText())
    }
    @Test fun tomlTaxonomyTagsAndBareDateAreRead() {
        val toml = FakePublisher(mutableMapOf("src/content/post/z.md" to "+++\ntitle = \"Rails\"\ndate = 2026-01-30\n\n[taxonomies]\ntags = [\"walks\", \"railway\"]\n+++\n\nSleepers.\n"))
        val z = PostCache(File(tmp.root, "t.json")).update(toml, profile).single()
        assertEquals("Rails", z.title); assertEquals(listOf("walks", "railway"), z.tags)
        assertEquals(Instant.parse("2026-01-30T00:00:00Z").toEpochMilli(), z.date)
    }
    // Review Focus 5
    @Test fun secondUpdateReadsOnlyChangedBlobs() {
        val cache = PostCache(File(tmp.root, "c.json")); cache.update(pub, profile); val first = pub.reads
        files["src/content/post/b.md"] = post("Ferry night", "2 Apr 2026"); files.remove("src/content/post/c.mdx")
        val posts = cache.update(pub, profile)
        assertEquals(first + 1, pub.reads); assertEquals("Ferry night", posts.first().title); assertFalse(posts.any { it.path.endsWith("c.mdx") })
    }
    // Review Focus 5
    @Test fun cacheSurvivesRestart() {
        val before = PostCache(File(tmp.root, "c.json")).update(pub, profile)
        assertEquals(before, PostCache(File(tmp.root, "c.json")).posts())
        File(tmp.root, "c.json").writeText("{broken"); assertEquals(emptyList<PostMeta>(), PostCache(File(tmp.root, "c.json")).posts())
    }
    @Test fun failedWriteKeepsTheLastFileAndStillReturnsTheList() {
        assumeFalse(System.getProperty("user.name") == "root")
        val dir = tmp.newFolder("w"); val c = PostCache(File(dir, "c.json")); val first = c.update(pub, profile); dir.setWritable(false)
        try {
            files["src/content/post/b.md"] = post("Ferry night", "2 Apr 2026")
            assertEquals("Ferry night", c.update(pub, profile).first().title); assertEquals("Ferry night", c.posts().first().title)
            assertEquals(first, PostCache(File(dir, "c.json")).posts())
        } finally { dir.setWritable(true) }
    }
    // Review Focus 4
    @Test fun postTheFilterLeftOutIsListedByName() {
        val big = object : Publisher by FakePublisher(mutableMapOf("src/content/post/big.md" to "x", "src/content/post/a.md" to post("A", "2026-01-02"))) {
            var reads = 0
            override fun read(path: String): ByteArray? { reads++; if (path.endsWith("big.md")) throw GitError.NotLocal(path) else return post("A", "2026-01-02").toByteArray() }
        }
        val cache = PostCache(File(tmp.root, "b.json")); val posts = cache.update(big, profile)
        val b = posts.first { it.path.endsWith("big.md") }
        assertEquals("big.md", b.title); assertEquals("big.md", b.rowText()); assertFalse(b.downloaded); assertTrue(posts.first { it.path.endsWith("a.md") }.downloaded)
        val reads = big.reads; assertEquals(posts, cache.update(big, profile)); assertEquals(reads, big.reads)   // cached by blob id, never retried
    }
    // Projection is per path and per current profile; facts are per blob
    @Test fun sameBlobAtTwoPathsRenameAndRuleChange() {
        val text = post("Twin", "2026-01-02", "draft: true\n")
        val files2 = mutableMapOf("src/content/notes/x.md" to text, "src/content/post/x.md" to text); val p = FakePublisher(files2)
        val cache = PostCache(File(tmp.root, "d.json")); val first = cache.update(p, profile)
        assertEquals(setOf("src/content/notes/x.md", "src/content/post/x.md"), first.map { it.path }.toSet()); assertEquals(1, p.reads)
        assertTrue(first.first { it.path.startsWith("src/content/notes/") }.draft); assertFalse(first.first { it.path.startsWith("src/content/post/") }.draft)
        files2.remove("src/content/post/x.md"); files2["src/content/post/renamed.md"] = text
        assertTrue(cache.update(p, profile).any { it.path == "src/content/post/renamed.md" }); assertEquals(1, p.reads)
        val noRule = profile.copy(folders = profile.folders.map { it.copy(draft = null) })
        assertFalse(cache.update(p, noRule).first { it.path.startsWith("src/content/notes/") }.draft); assertEquals(1, p.reads)
    }
    @Test fun olderPostWithAnotherDateKeyIsStillDated() {
        val f = folder("src/content/post").copy(template = listOf(Field("publishDate", "date", "double iso-z")))
        val p = FakePublisher(mutableMapOf("src/content/post/old.md" to "---\ntitle: \"Old\"\npubDate: 2019-05-01\n---\n\nx\n"))
        val old = PostCache(File(tmp.root, "k.json")).update(p, profile.copy(folders = listOf(f))).single()
        assertEquals(Instant.parse("2019-05-01T00:00:00Z").toEpochMilli(), old.date)
    }
    @Test fun rowTextNeverSplitsASurrogatePair() {
        val m = PostMeta("p.md", "0".repeat(40), null, "a".repeat(199) + "\uD83D\uDE00" + " tail", null, null, emptyList(), 0, false)
        assertEquals("a".repeat(199) + "...", m.rowText())
        assertEquals("b".repeat(200) + "...", m.copy(text = "b".repeat(250)).rowText())
    }
    @Test fun rootAndOverlappingFoldersGiveEachPostOneOwner() {
        val p = FakePublisher(mutableMapOf("a.md" to post("A", "2026-01-01"), "README.txt" to "x",
            "src/content/post/x/index.md" to post("X", "2026-01-02", "draft: true\n")))
        val overlap = profile.copy(folders = listOf(folder(""), folder("src/content/post"),
            folder("src/content/post/x", draft = DraftRule("draft", "true", "false"))))
        val posts = PostCache(File(tmp.root, "o.json")).update(p, overlap)
        assertEquals(listOf("src/content/post/x/index.md", "a.md"), posts.map { it.path })
        assertTrue(posts.first().draft)                                  // owned by the deepest listed folder, whose rule applies
    }
    @Test fun draftIsATypedBoolean() {
        val p = FakePublisher(mutableMapOf("src/content/notes/s.md" to post("S", "2026-01-02", "draft: \"true\"\n"),
            "src/content/notes/b.md" to post("B", "2026-01-03", "draft: True\n")))
        val posts = PostCache(File(tmp.root, "y.json")).update(p, profile)
        assertFalse(posts.first { it.path.endsWith("s.md") }.draft); assertTrue(posts.first { it.path.endsWith("b.md") }.draft)
    }
    @Test fun searchIgnoresCaseAndPolishDiacritics() {
        val cache = PostCache(File(tmp.root, "c.json")); cache.update(pub, profile); val reads = pub.reads
        assertEquals(listOf("src/content/post/a.md"), cache.search("zrodlo").map { it.path })
        assertEquals(listOf("src/content/post/a.md"), cache.search("#SPACERY kamienia").map { it.path })
        assertEquals(emptyList<PostMeta>(), cache.search("spacery ferry"))
        assertEquals(cache.posts(), cache.search("  "))
        assertEquals(reads, pub.reads)
    }

    @Test fun aHeadlineUsesTheWordsOfLinksAndSkipsPhotosWithoutLosingSearchResults() {
        val disk = File(tmp.root, "links.json")
        val path = "src/content/notes/sea.md"
        val source = "![Gulls](/beach.jpg)\n\n[Low tide](https://example.org/hours) at six. We took a walk."
        val publisher = FakePublisher(mutableMapOf(path to source))
        val first = PostCache(disk).update(publisher, profile).single()
        val cache = PostCache(disk)
        val row = cache.posts().single()
        assertEquals(first, row)
        assertNull(row.title)
        assertEquals("Low tide at six", row.headline())
        assertEquals("We took a walk.", row.rowText().afterHeadline(row.headline()))
        assertEquals(1, row.photos)
        assertEquals(listOf(row), cache.search("gulls beach.jpg hours"))
        assertEquals(1, publisher.reads)

        // A snapshot from before the separate preview has only the searchable rendering.
        publisher.files["src/content/notes/tide.md"] = post("Low tide at six", "2026-01-02", body = source)
        val both = cache.update(publisher, profile)
        val old = disk.readText().replace(",\"preview\":\"${row.text}\"", "")
        assertFalse(old.contains("\"preview\":"))
        disk.writeText(old)
        val restored = PostCache(disk)
        val partial = object : Publisher by publisher {
            override fun read(path: String): ByteArray? = null
        }
        assertTrue(restored.update(partial, profile).all { it.downloaded && it.text.contains("beach.jpg") })
        assertEquals(both, restored.update(publisher, profile))
        assertEquals(both, PostCache(disk).update(publisher, profile))
        assertEquals(both, restored.search("gulls beach.jpg hours"))
        assertEquals(4, publisher.reads)
    }

    @Test fun nullReadStaysUnavailableAcrossRestartAndRename() {
        val file = File(tmp.root, "missing.json")
        val path = "src/content/post/missing.md"
        val entries = mutableMapOf(path to "omitted bytes")
        val p = object : Publisher by FakePublisher(entries) {
            var reads = 0
            override fun read(path: String): ByteArray? {
                reads++
                return null
            }
        }
        val first = PostCache(file).update(p, profile).single()
        assertEquals(PostMeta(path, Publishers.blobId("omitted bytes".toByteArray()), "missing.md", "",
            null, null, emptyList(), 0, false, false), first)
        val renamed = "src/content/post/renamed.md"
        entries[renamed] = entries.remove(path)!!
        val restarted = PostCache(file)
        assertEquals(listOf(first), restarted.posts())
        assertEquals(first.copy(path = renamed, title = "renamed.md"), restarted.update(p, profile).single())
        assertEquals(1, p.reads)
    }

    @Test fun malformedUtf8UsesTheWholeFileAndCountsOnlyMarkdownImages() {
        val path = "src/content/post/raw.md"
        val markdown = "---\ntitle: Looks valid\ndate: 2026-01-02\n---\n\n" +
            "**Bright** ![alt][photo] `![not an image](/fake)` Broken "
        val bytes = markdown.toByteArray() + byteArrayOf(0xFF.toByte()) + "\n\n[photo]: /real.png\n".toByteArray()
        val p = object : Publisher by FakePublisher(mutableMapOf()) {
            override fun list(prefix: String) = listOf(TreeEntry(path, Publishers.blobId(bytes), 0x81A4))
            override fun read(path: String) = bytes
        }
        val row = PostCache(File(tmp.root, "raw.json")).update(p, profile).single()
        assertTrue(row.downloaded)
        assertNull(row.title)
        assertNull(row.date)
        assertTrue(row.text.contains("Looks valid"))
        assertTrue(row.text.contains("Bright"))
        assertTrue(row.text.contains("Broken \uFFFD"))
        assertFalse(row.text.contains("**Bright**"))
        assertEquals(1, row.photos)
    }

    @Test fun savedFactsSurviveRemovalAndProjectCurrentKeysWithoutReadingAgain() {
        val file = File(tmp.root, "facts.json")
        val path = "src/content/post/x.md"
        val source = post("Default title", "2026-01-02", """
            heading: Custom title
            customDate: invalid
            categories: []
            tags: [fallback]
            customLanguage: en
            language: pl
            lang: fr
        """.trimIndent() + "\n")
        val entries = mutableMapOf(path to source)
        val p = FakePublisher(entries)
        val firstCache = PostCache(file)
        assertEquals("Default title", firstCache.update(p, profile).single().title)
        entries.clear()
        assertEquals(emptyList<PostMeta>(), firstCache.update(p, profile))
        val restarted = PostCache(file)
        assertEquals(emptyList<PostMeta>(), restarted.posts())
        entries[path] = source
        val custom = folder("src/content/post").copy(
            languageKey = "lang",
            template = listOf(Field("heading", "title", "plain"), Field("customDate", "date", "plain"),
                Field("categories", "tags", "inline plain"), Field("customLanguage", "language", "plain")),
        )
        val row = restarted.update(p, profile.copy(folders = listOf(custom))).single()
        assertEquals("Custom title", row.title)
        assertNull(row.date)
        assertEquals(emptyList<String>(), row.tags)
        assertEquals("en", row.language)
        val withoutLanguageField = custom.copy(template = custom.template.filterNot { it.kind == "language" })
        assertEquals("fr", restarted.update(p, profile.copy(folders = listOf(withoutLanguageField))).single().language)
        assertEquals(1, p.reads)
    }

    @Test fun changesFollowNewSnapshots() {
        val cache = PostCache(File(tmp.root, "changes.json"))
        val start = cache.changes.value
        val first = cache.update(pub, profile)
        val afterFirst = cache.changes.value
        assertTrue(afterFirst > start)
        val noTip = object : Publisher by pub {
            override fun hasLocalTip() = false
        }
        assertEquals(first, cache.update(noTip, profile))
        assertEquals(afterFirst, cache.changes.value)
        files["src/content/post/b.md"] = post("Ferry night", "2 Apr 2026")
        val raced = object : Publisher by pub {
            override fun read(path: String) = post("Other blob", "2026-01-03").toByteArray()
        }
        assertEquals(first, cache.update(raced, profile))
        assertEquals(afterFirst, cache.changes.value)
        assertEquals("Ferry night", cache.update(pub, profile).first().title)
        assertTrue(cache.changes.value > afterFirst)
    }

    @Test fun failedWriteLeavesDiskUnchangedButSearchUsesNewMemoryProjection() {
        val dir = tmp.newFolder("blocked-stage")
        val file = File(dir, "post-cache.json")
        val cache = PostCache(file)
        val first = cache.update(pub, profile)
        val blocker = File(dir, "post-cache.json.tmp")
        assertTrue(blocker.mkdir())
        File(blocker, "keep").writeText("non-empty directory blocks stage creation")
        files["src/content/post/b.md"] = post("Ferry night", "2 Apr 2026")
        val updated = cache.update(pub, profile)
        assertEquals("Ferry night", updated.first().title)
        assertEquals(listOf(updated.first()), cache.search("ferry night"))
        assertEquals(first, PostCache(file).posts())
    }
}
