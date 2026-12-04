package pl.rycerz.wpisnik.core.site

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteDetectTest {
    private fun gen(vararg paths: String) = SiteDetect.detect(paths.toSet()).generator

    @Test fun eachGeneratorIsDetectedByItsMarkers() {
        assertEquals("astro", gen("astro.config.mjs", "src/content/post/a.md"))
        assertEquals("astro", gen("astro.config.ts"))
        assertEquals("hugo", gen("hugo.toml"))
        assertEquals("hugo", gen("hugo.yaml"))
        assertEquals("hugo", gen("hugo.json"))
        assertEquals("hugo", gen("config.toml", "content/posts/a.md"))
        assertEquals("zola", gen("config.toml", "content/blog/a.md", "templates/index.html"))
        assertEquals("jekyll", gen("_config.yml", "_posts/2026-01-01-a.md"))
        assertEquals("plain", gen("_config.yml", "notes/a.md"))
        assertEquals("plain", gen("config.toml"))
        assertEquals("plain", gen("docs/astro.config.mjs"))
        assertEquals("plain", gen("README.md"))
        assertEquals("astro", gen("astro.config.mjs", "hugo.toml"))
        assertEquals("plain", gen("astro.config.mjs/nested"))
        assertEquals("plain", gen("config.toml", "content"))
        assertEquals("plain", gen("docs/hugo.toml"))
    }

    private fun detectWithRule(rule: DetectRule, vararg paths: String): String {
        val plain = Presets.all.last()
        val custom = plain.copy(generator = "custom", detect = listOf(rule))
        return SiteDetect.detect(paths.toSet(), listOf(custom, plain)).generator
    }

    @Test fun rootGlobInclusionsMatchFilenamePatterns() {
        for (marker in listOf("site-*.[jt]s", "site-*.?s", "site-*.{js,ts}")) {
            val rule = DetectRule(listOf(marker))
            assertEquals(marker, "custom", detectWithRule(rule, "site-main.ts"))
            assertEquals(marker, "plain", detectWithRule(rule, "docs/site-main.ts"))
        }
        assertEquals("plain", detectWithRule(DetectRule(listOf("site-*.[jt]s")), "site-main.rs"))
        assertEquals("custom", detectWithRule(DetectRule(listOf("site-*.[jt]s")), "site-a\nb.js"))
        val exact = DetectRule(listOf("site-?.js"))
        assertEquals("custom", detectWithRule(exact, "site-?.js"))
        assertEquals("plain", detectWithRule(exact, "site-a.js"))
    }

    @Test fun rootGlobExclusionsRejectOnlyMatchingRootNames() {
        for (marker in listOf("site-*.[jt]s", "site-*.?s")) {
            val rule = DetectRule(listOf("engine.toml"), none = listOf(marker))
            assertEquals(marker, "plain", detectWithRule(rule, "engine.toml", "site-main.js"))
            assertEquals(marker, "custom", detectWithRule(rule, "engine.toml", "nested/site-main.js"))
            assertEquals(marker, "custom", detectWithRule(rule, "engine.toml", "site-main.css"))
        }
    }

    @Test fun rootGlobsMatchDecodedGitNames() {
        assertEquals("hugo", gen("caf\u00e9.md", "hugo.toml"))
        assertEquals("custom", detectWithRule(DetectRule(listOf("caf\u00e9-*.js")), "caf\u00e9-\u65e5.js"))
    }

    @Test fun adjacentStarsMatchLineBreaksInRootNames() {
        val marker = "site-**.js"
        val root = "site-a\nb.js"
        assertEquals("custom", detectWithRule(DetectRule(listOf(marker)), root))
        val exclusion = DetectRule(listOf("engine"), none = listOf(marker))
        assertEquals("plain", detectWithRule(exclusion, "engine", root))
        assertEquals("custom", detectWithRule(exclusion, "engine", "nested/$root"))
        assertEquals("custom", detectWithRule(DetectRule(listOf("path-\\**.[!a-c]")), "path-*\n.z"))
        assertEquals("plain", detectWithRule(DetectRule(listOf("path-\\**.[!a-c]")), "path-x.z"))
        assertEquals("plain", detectWithRule(DetectRule(listOf("path-\\**.[!a-c]")), "path-*.b"))
    }

    @Test fun recordsCarryTheSpecTable() {
        val p = Presets.all.associateBy { it.generator }
        assertEquals(listOf("astro", "hugo", "zola", "jekyll", "plain"), Presets.all.map { it.generator })
        assertEquals(listOf(false, true, true, true, false), Presets.all.map { it.draftNative })
        val draft = DraftRule("draft", "true", "false")
        assertEquals(draft, p.getValue("astro").draft)
        assertEquals(draft, p.getValue("hugo").draft)
        assertEquals(draft, p.getValue("zola").draft)
        assertEquals(DraftRule("published", "false", "true"), p.getValue("jekyll").draft)
        assertFalse(p.getValue("astro").template.any { it.kind == "tags" })
        assertEquals("taxonomies.tags", p.getValue("zola").tagsKey)
        assertEquals("toml", p.getValue("zola").format)
        assertEquals("{yyyy}-{mm}-{dd}-{slug}.md", p.getValue("jekyll").fileName)
        assertEquals(listOf("src/content/*", "src/pages/blog", "src/data/*"), p.getValue("astro").postFolders)
        assertEquals(listOf("**"), p.getValue("plain").postFolders)
        assertNull(p.getValue("plain").media)
    }

    @Test fun presetsAreDataThatRoundTripsThroughJson() {
        val json = Json.encodeToString(Presets.all)
        assertEquals(Presets.all, Json.decodeFromString<List<Preset>>(json))

        val field = Field("author", "constant", "double", "Ola")
        val folder = Folder("", true, "yaml", listOf(field), "{slug}.md", false, null, null, null, emptyList(), false)
        val profile = SiteProfile("plain", listOf(folder), "", MediaRule("", "", "beside-post"), null, null)
        assertEquals(profile, Json.decodeFromString<SiteProfile>(Json.encodeToString(profile)))
        assertEquals(folder, profile.folder(""))
        assertFalse(folder.detected)
        assertFalse(folder.draftSwitch)
        assertThrows(NoSuchElementException::class.java) { profile.folder("missing") }
    }

    @Test fun aNewGeneratorIsOneRecord() {
        val plain = Presets.all.last()
        val eleventy = plain.copy(generator = "eleventy", detect = listOf(DetectRule(listOf("eleventy.config.js"))))
        assertEquals("eleventy", SiteDetect.detect(setOf("eleventy.config.js", "posts/a.md"), Presets.all.dropLast(1) + eleventy + plain).generator)
        assertEquals("eleventy", SiteDetect.detect(setOf("eleventy.config.js"), listOf(plain, eleventy)).generator)
    }

    @Test fun mediaAddressFollowsTheFolder() {
        assertEquals("/media", mediaUrlPrefix("public/media"))
        assertEquals("/images", mediaUrlPrefix("static/images"))
        assertEquals("/assets/images", mediaUrlPrefix("assets/images"))
        assertEquals("/img/2026", mediaUrlPrefix("public/img/2026"))
        assertEquals("/static/images", mediaUrlPrefix("public/static/images"))
    }

    @Test fun mediaRuleIsValidatedBeforeItIsSaved() {
        listOf(
            MediaRule("", "", "beside-post"),
            MediaRule("public/media", "/media", "sha256-sharded"),
            MediaRule("static/uploads", "/", "slug-n"),
            MediaRule("assets/img", "/assets/img", "slug-n"),
        ).forEach { assertTrue(it.toString(), it.valid()) }
        listOf(
            MediaRule("", "", "slug-n"),
            MediaRule("/srv/media", "/media", "slug-n"),
            MediaRule("public/../x", "/x", "slug-n"),
            MediaRule(".git/x", "/x", "slug-n"),
            MediaRule("public/.GIT", "/x", "slug-n"),
            MediaRule("public//x", "/x", "slug-n"),
            MediaRule("public/x/", "/x", "slug-n"),
            MediaRule("./x", "/x", "slug-n"),
            MediaRule("public\\x", "/x", "slug-n"),
            MediaRule("public/\u0085x", "/x", "slug-n"),
            MediaRule("public/media", "//cdn.example.org/m", "slug-n"),
            MediaRule("public/media", "media", "slug-n"),
            MediaRule("public/media", "https://cdn.example.org/m", "slug-n"),
            MediaRule("public/media", "/a/../b", "slug-n"),
            MediaRule("public/media", "/m?x=1", "slug-n"),
            MediaRule("public/media", "/m#fragment", "slug-n"),
            MediaRule("public/media", "/m x", "slug-n"),
            MediaRule("public/media", "/m/", "slug-n"),
            MediaRule("public/media", "/media", "unknown"),
            MediaRule("x", "/x", "beside-post"),
        ).forEach { assertFalse(it.toString(), it.valid()) }
    }

    @Test fun draftVisibilityIsTyped() {
        val d = DraftRule("draft", "true", "false")
        val p = DraftRule("published", "false", "true")
        assertTrue(d.hides("true", "plain"))
        assertTrue(d.hides("True", "plain"))
        assertTrue(p.hides("FALSE", "plain"))
        assertFalse(d.hides("true", "double"))
        assertFalse(d.hides("true", "single"))
        assertFalse(d.hides("false", "plain"))
        assertFalse(d.hides("tRuE", "plain"))
        assertFalse(d.hides(null, null))
        assertFalse(p.hides("true", "plain"))
    }
}
