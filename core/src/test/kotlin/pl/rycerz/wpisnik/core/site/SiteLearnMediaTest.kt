package pl.rycerz.wpisnik.core.site

import java.io.File
import pl.rycerz.wpisnik.core.git.TreeEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import pl.rycerz.wpisnik.core.git.GitError

class SiteLearnMediaTest {
    private val astroMedia = Presets.all.first { it.generator == "astro" }.media
    private val besidePost = MediaRule("", "", "beside-post")
    private val hash = "e31f26e3fa3d256eb21b377296a0d7f6779db0d650646612f231b9192f3adce3"

    private fun learn(tree: FixtureTree) = SiteLearn.learn(SiteDetect.detect(tree.paths), tree.entries, tree::read)

    private fun post(day: Int, body: String, extraHeader: String = "") =
        "---\ntitle: A\npubDate: 2026-01-${day.toString().padStart(2, '0')}T10:00:00Z\n$extraHeader---\n\n$body\n"

    private fun astro(vararg files: Pair<String, String>) = FixtureTree.of("astro.config.mjs" to "", *files)

    // Review Focus 4: both images in the worked example use the same shard layout.
    @Test fun workedExampleMedia() {
        assertEquals(MediaRule("public/media", "/media", "sha256-sharded"), learn(FixtureTree.resource("sites/astro")).media)
    }

    @Test fun mediaEvidence() {
        val jekyll = FixtureTree.of(
            "_config.yml" to "",
            "_posts/2026-01-02-a.md" to "---\ntitle: a\n---\n\n![x](/assets/img/x.webp)\n",
            "assets/img/x.webp" to "a",
        )
        assertEquals(MediaRule("assets/img", "/assets/img", "slug-n"), learn(jekyll).media)
    }

    @Test fun noImageEvidenceUsesThePublishedDefaultFolderLayout() {
        val tree = FixtureTree.of("hugo.toml" to "", "content/posts/a/index.md" to "Ordinary notes without a header.")
        val profile = learn(tree)
        val folder = profile.folder(profile.defaultFolder)
        assertEquals("content/posts", folder.path)
        assertFalse(folder.detected)
        assertFalse(folder.bundle)
        assertEquals(Presets.all.single { it.generator == "hugo" }.media, profile.media)
    }

    @Test fun examplesAndCommentsDoNotVoteForTheMediaFolder() {
        val example = "![example](/demo/x.webp)"
        val examples = listOf(
            "```markdown\n$example\n$example\n```",
            "~~~\n$example\n$example\n~~~",
            "    $example\n    $example",
            "Try `$example` or ``$example``.",
            "<!-- $example\n$example -->",
            "\\$example \\$example",
            "An unclosed ![ precedes [a regular link](/demo/x.webp).",
        )
        for (text in examples) {
            val tree = astro("src/content/blog/a.md" to post(2, "$text\n\n![real](/photos/x.webp)"),
                "public/demo/x.webp" to "", "public/photos/x.webp" to "")
            assertEquals(text, MediaRule("public/photos", "/photos", "slug-n"), learn(tree).media)
        }
    }

    @Test fun imageTitlesAndReferenceDefinitionsUseTheirRenderedDestination() {
        val bodies = listOf(
            "![...](</photos/x.webp> \"caption\")",
            "![nested [alt]](/photos/x.webp 'caption')",
            "![photo][pic]\n\n[pic]: /photos/x.webp",
        )
        for (body in bodies) {
            val tree = astro("src/content/blog/a.md" to post(2, body), "public/photos/x.webp" to "")
            assertEquals(body, MediaRule("public/photos", "/photos", "slug-n"), learn(tree).media)
        }
    }

    @Test fun absoluteEvidenceRequiresExactlyOneTreeRootAndAUsableFolder() {
        for (roots in listOf(
            emptyList(),
            listOf("public/media/x.webp", "static/media/x.webp"),
            listOf("public/media/x.webp", "media/x.webp"),
            listOf("static/media/x.webp", "media/x.webp"),
            listOf("public/media/x.webp", "static/media/x.webp", "media/x.webp"),
        )) {
            val tree = astro("src/content/blog/a.md" to post(2, "![x](/media/x.webp)"), *roots.map { it to "" }.toTypedArray())
            assertEquals(roots.toString(), astroMedia, learn(tree).media)
        }
        for (file in listOf("public/x.webp", "static/x.webp", "x.webp")) {
            val tree = astro("src/content/blog/a.md" to post(2, "![x](/x.webp)"), file to "")
            assertEquals(file, astroMedia, learn(tree).media)
        }
        for (root in listOf("public/", "static/", "")) {
            val path = "e3/1f/26/$hash.webp"
            val tree = astro("src/content/blog/a.md" to post(2, "![x](/$path)"), "$root$path" to "")
            assertEquals(root, astroMedia, learn(tree).media)
        }
    }

    @Test fun shardNamingRequiresBothTheHashAndItsThreeDirectories() {
        for (path in listOf("media/e3/1f/27/$hash.webp", "media/e3/1f/26/${hash.dropLast(1)}.webp", "media/e3/1f/26/$hash")) {
            val tree = astro("src/content/blog/a.md" to post(2, "![x](/$path)"), "static/$path" to "")
            assertEquals(MediaRule("static/${path.substringBeforeLast('/')}", "/${path.substringBeforeLast('/')}", "slug-n"), learn(tree).media)
        }
    }

    @Test fun aLargeFolderFitsInABoundedHeapAndReadsEveryPostOnce() {
        val java = File(System.getProperty("java.home"), "bin/java")
        val process = ProcessBuilder(
            java.path, "-Xmx64m",
            "-Duser.home=${System.getProperty("user.home")}",
            "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}",
            "-cp", System.getProperty("java.class.path"), MediaSampleHeapCheck::class.java.name,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
    }

    @Test fun relativeEvidenceMustExistBesideThePost() {
        val path = "src/content/blog/a/index.md"
        val image = "src/content/blog/a/x.webp"
        assertEquals(besidePost, learn(astro(path to post(2, "![x](./x.webp)"), image to "")).media)
        assertEquals(besidePost, learn(astro(path to post(2, "![x](x.webp)"), image to "")).media)
        assertEquals(astroMedia, learn(astro(path to post(2, "![x](x.webp)"), "src/content/blog/x.webp" to "")).media)
    }

    @Test fun fallbackUsesOnlyTheDefaultFoldersBundleAndThePresetsBundleSupport() {
        val bundles = FixtureTree.of(
            "hugo.toml" to "",
            "content/posts/a/index.md" to post(2, ""),
            "content/posts/b/index.md" to post(3, ""),
        )
        assertEquals(besidePost, learn(bundles).media)
        val withEvidence = FixtureTree(bundles.files + mapOf(
            "content/posts/a/index.md" to post(2, "![x](/uploads/x.webp)").toByteArray(),
            "static/uploads/x.webp" to byteArrayOf(),
        ))
        assertEquals(MediaRule("static/uploads", "/uploads", "slug-n"), learn(withEvidence).media)
        assertEquals(astroMedia, learn(astro("src/content/blog/a/index.md" to post(2, ""))).media)
        val hugo = FixtureTree.of(
            "hugo.toml" to "",
            "content/posts/a.md" to post(2, ""),
            "content/blog/b/index.md" to post(3, ""),
        )
        assertEquals(Presets.all.first { it.generator == "hugo" }.media, learn(hugo).media)
        assertEquals(MediaRule("", "", "slug-n"), learn(FixtureTree.of("notes/a.md" to post(2, ""))).media)
    }

    @Test fun frequencyWinsAndTiesUseTheNewestPostAcrossFolders() {
        fun tree(secondOldReference: Boolean) = astro(
            "src/content/blog/z-new.md" to post(3, "![new](/new/one.webp)"),
            "src/content/archive/a-old.md" to post(2, "![old](/old/one.webp)\n" +
                if (secondOldReference) "![old](/old/two.webp)" else ""),
            "public/new/one.webp" to "", "static/old/one.webp" to "", "static/old/two.webp" to "",
        )
        assertEquals(MediaRule("static/old", "/old", "slug-n"), learn(tree(true)).media)
        assertEquals(MediaRule("public/new", "/new", "slug-n"), learn(tree(false)).media)
    }

    @Test fun undatedAndSameDateTiesAreStableUnderTreeReordering() {
        for (date in listOf("", "pubDate: 2026-01-03T10:00:00Z\n")) {
            val tree = astro(
                "src/pages/blog/a.md" to "---\ntitle: A\n${date}---\n![a](/first/x.webp)\n![b](/second/x.webp)",
                "src/pages/blog/z.md" to "---\ntitle: Z\n${date}---\n![z](/third/x.webp)",
                "public/first/x.webp" to "", "public/second/x.webp" to "", "public/third/x.webp" to "",
            )
            val expected = MediaRule("public/first", "/first", "slug-n")
            val preset = SiteDetect.detect(tree.paths)
            assertEquals(expected, learn(tree).media)
            assertEquals(expected, SiteLearn.learn(preset, tree.entries.reversed(), tree::read).media)
        }
    }

    @Test fun onlyBodiesInDetectedFoldersNewestTwentyAreUsedAndNoFileIsReadTwice() {
        // If any of archive, the oldest blog post, or the header voted, /ignored would win.
        val blog = (1..21).map { day ->
            val body = when (day) {
                1 -> "![old](/ignored/old.webp)\n![old](/ignored/old.webp)"
                2 -> "![kept](/kept/yes.webp)"
                else -> ""
            }
            "src/content/blog/post-${22 - day}.md" to post(day, body, "example: '![header](/ignored/header.webp)'\n")
        }
        val tree = astro(
            *blog.toTypedArray(),
            "src/content/archive/a.md" to "---\ntitle: Undated\n---\n![a](/ignored/archive.webp)\n![b](/ignored/archive.webp)",
            "src/content/blog/not-local.md" to "", "src/content/blog/missing.md" to "",
            "public/ignored/old.webp" to "", "public/ignored/archive.webp" to "", "public/ignored/header.webp" to "",
            "public/kept/yes.webp" to "",
        )
        val reads = mutableListOf<String>()
        val profile = SiteLearn.learn(SiteDetect.detect(tree.paths), tree.entries) { path ->
            reads += path
            when (path.substringAfterLast('/')) {
                "not-local.md" -> throw GitError.NotLocal(path)
                "missing.md" -> null
                else -> tree.read(path)
            }
        }
        assertFalse(profile.folder("src/content/archive").detected)
        assertEquals(MediaRule("public/kept", "/kept", "slug-n"), profile.media)
        assertEquals(tree.paths.filter { it.endsWith(".md") }.sorted(), reads.sorted())
    }

    @Test fun headerlessMarkdownCanVoteButAnUnreadableHeaderCannot() {
        val tree = astro(
            "src/pages/blog/a.md" to post(2, ""),
            "src/pages/blog/b.md" to "![real](/kept/x.webp)",
            "src/pages/blog/c.md" to "---\n![not a body](/ignored/x.webp)\n![not a body](/ignored/x.webp)\n---\n",
            "public/kept/x.webp" to "", "public/ignored/x.webp" to "",
        )
        assertEquals(MediaRule("public/kept", "/kept", "slug-n"), learn(tree).media)
    }

    @Test fun onePostInTwoDetectedFoldersDoesNotVoteTwice() {
        val tree = FixtureTree.of(
            "notes/a/index.md" to post(2, "![old](/old/x.webp)"),
            "notes/z.md" to post(3, "![new](/new/x.webp)"),
            "public/old/x.webp" to "", "public/new/x.webp" to "",
        )
        assertEquals(MediaRule("public/new", "/new", "slug-n"), learn(tree).media)
    }
}

// Run in a child JVM so the heap bound is independent of the Gradle test worker.
object MediaSampleHeapCheck {
    @JvmStatic fun main(args: Array<String>) {
        val privateHome = File(System.getenv("HOME"))
        check(File(System.getProperty("user.home")) == privateHome) { "Child JVM did not inherit the worker home" }
        check(File(System.getProperty("java.io.tmpdir")) == File(privateHome.parentFile, "tmp")) { "Child JVM did not inherit the worker temp directory" }
        val count = 1200
        val directory = "src/content/blog/"
        val posts = (1..count).map { TreeEntry("${directory}${it.toString().padStart(4, '0')}.md", "", 0x81a4) }
        val image = TreeEntry("public/photos/image.webp", "", 0x81a4)
        val filler = "x".repeat(80_000)
        val reads = mutableSetOf<String>()
        val preset = Presets.all.single { it.generator == "astro" }
        val profile = SiteLearn.learn(preset, posts + image) { path ->
            check(reads.add(path))
            val newest = path == posts.last().path
            val date = if (newest) "2026-02-01" else "2026-01-01"
            val body = if (newest) "![real](/photos/image.webp)\n\n" else ""
            "---\ntitle: example\ndate: $date\n---\n$body$filler".toByteArray()
        }
        check(reads.size == count)
        check(profile.media == MediaRule("public/photos", "/photos", "slug-n"))
    }
}
