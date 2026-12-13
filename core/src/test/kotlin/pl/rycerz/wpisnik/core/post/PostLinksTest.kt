package pl.rycerz.wpisnik.core.post

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile

class PostLinksTest {
    private val folder = Folder("posts", true, "yaml", emptyList(), "{slug}.md", false, null, null, null,
        emptyList(), false)
    private val profile = SiteProfile("plain", listOf(folder), "posts", MediaRule("", "", "beside-post"),
        "https://example.org/journal/", "/blog/{slug}/")
    private val facts = PostLinkFacts()
    private fun link(path: String = "posts/bay.md", detail: PostLinkFacts = facts,
        site: SiteProfile = profile, draft: Boolean = false) = PostLinks.address(site, path, detail, draft)

    @Test fun legacyProfileInheritsAndAnExplicitEmptyPatternDisablesTheLink() {
        val old = Json.encodeToString(profile)
        assertFalse(old.contains("\"permalink\":null"))
        val restored = Json.decodeFromString<SiteProfile>(old)
        assertEquals("https://example.org/journal/blog/bay/", link(site = restored))
        val disabled = profile.copy(folders = listOf(folder.copy(permalink = "")))
        assertNull(link(site = disabled))
        assertNull(link(site = disabled, detail = facts.copy(overridePath = "/mine")))
        assertNull(link(site = profile.copy(siteUrl = null)))
        assertNull(link(site = profile.copy(permalink = null)))
        assertNull(link(draft = true))
        assertNull(link(path = "unknown/post.md"))
        assertNull(link(path = "posts/_index.md"))
    }

    @Test fun deepestFolderAndBundleIndexUseTheirOwnSlug() {
        val posts = profile.copy(folders = listOf(folder, folder.copy(path = "posts/news", permalink = "/news/{slug}")))
        assertEquals("https://example.org/journal/news/ferry", link("posts/news/ferry/index.mdx", site = posts))
        assertEquals("https://example.org/journal/blog/ferry/", link("posts/ferry/index.md"))
        assertEquals("https://example.org/journal/blog/2026-03-19-ferry/", link("posts/2026-03-19-ferry.md"))
        assertEquals("https://example.org/journal/blog/%C5%82%C3%B3d%C5%BA-bay/", link("posts/łódź-bay.md"))
        assertEquals("https://example.org/journal/blog/red_fox/", link(detail = facts.copy(slug = "red_fox")))
    }

    @Test fun inferredAddressesSkipGeneratorSpecificConversions() {
        val zola = profile.copy(generator = "zola")
        for (name in listOf("2026-03-19-ferry", "red_fox", "łódź", "v1.2", "pier--walk")) {
            assertNull(name, link("posts/$name.md", site = zola))
        }
        assertEquals("https://example.org/journal/blog/old-pier/", link("posts/old-pier.md", site = zola))
        val astro = profile.copy(generator = "astro")
        assertNull(link("posts/v1.2.md", site = astro))
        assertNull(link("posts/_private.md", site = astro))
        assertEquals("https://example.org/journal/blog/stable/", link("posts/v1.2.md", facts.copy(slug = "stable"), astro))
        val jekyll = profile.copy(generator = "jekyll",
            folders = listOf(folder.copy(fileName = "{yyyy}-{mm}-{dd}-{slug}.md")))
        assertNull(link("posts/bay.md", facts.copy(slug = "bay"), jekyll))
        assertEquals("https://example.org/journal/blog/bay/", link("posts/2026-03-19-bay.md", site = jekyll))
    }

    @Test fun ambiguousGeneratorFormattingDoesNotProduceGuessedLinks() {
        for (name in listOf("Łódź Bay", "red fox", "Bay", "bay!", "blue+sky", "a&b")) {
            assertNull(name, link("posts/$name.md"))
            assertNull(name, link(detail = facts.copy(slug = name)))
        }
        assertEquals("https://example.org/journal/blog/red-fox/",
            link("posts/Red Fox.md", detail = facts.copy(slug = "red-fox")))
        assertEquals("https://example.org/journal/Red%20Fox/",
            link("posts/Red Fox.md", detail = facts.copy(overridePath = "/Red%20Fox/")))
    }

    @Test fun unlistedFolderDoesNotOverrideTheOwnerOfAListedBundle() {
        val site = profile.copy(folders = listOf(folder, folder.copy(path = "posts/bay", listed = false, permalink = "")))
        assertEquals("https://example.org/journal/blog/bay/", link("posts/bay/index.md", site = site))
        assertNull(link("posts/bay/other.md", site = site))
    }

    @Test fun dateUsesTheSourceCalendarBeforeTheOffsetIsLost() {
        val site = profile.copy(permalink = "/{year}/{month}/{day}/{slug}.html")
        for (date in listOf("2026-01-01T00:01:00+14:00", "2026-01-01 23:59:59 -1200", "1 Jan 2026",
            "2026-01-01T00:00:00.002Z", "2026-01-01")) {
            assertEquals(date, "https://example.org/journal/2026/01/01/bay.html",
                link(site = site, detail = facts.copy(date = date)))
        }
        assertNull(link(site = site))
        assertNull(link(site = site, detail = facts.copy(date = "2026-02-29")))
        assertNull(link(site = site, detail = facts.copy(date = "2026-01-01T14:12:00")))
    }

    @Test fun datedNamesNeedAnUnambiguousDayWhenThePatternUsesTheDate() {
        val site = profile.copy(folders = listOf(folder.copy(fileName = "{yyyy}-{mm}-{dd}-{slug}.md")),
            permalink = "/{yyyy}/{mm}/{dd}/{slug}.html")
        val where = "https://example.org/journal/2024/02/29/"
        val detail = facts.copy(date = "2024-02-29T23:59:59-11:00")
        assertEquals(where + "lake.html", link("posts/2024-02-29-lake.md", facts, site))
        assertNull(link("posts/2024-02-29-lake.md", facts.copy(date = "2026-02-22"), site))
        assertNull(link("posts/2024-02-29-lake.md", facts.copy(date = "invalid"), site))
        assertEquals("https://example.org/journal/lake/", link("posts/2024-02-29-lake.md",
            facts.copy(date = "2026-02-22"), site.copy(permalink = "/{slug}/")))
        assertEquals(where + "lake.html", link("posts/2024-02-29-lake.md", detail, site))
        assertEquals(where + "bay.html", link("posts/2024-02-29-lake.md", detail.copy(slug = "bay"), site))
        assertNull(link("posts/2025-02-29-lake.md", detail, site))
    }

    @Test fun directLocalOverridesAreRootedInsideThePublicSiteAndEncodedOnce() {
        val site = profile.copy(siteUrl = "http://example.org:8080/a%20blog")
        assertEquals("http://example.org:8080/a%20blog/notes/a%20b/",
            link(site = site, detail = facts.copy(overridePath = "/notes/a%20b/")))
        assertEquals("http://example.org:8080/a%20blog/walk/%C5%82/",
            link(site = site, detail = facts.copy(overridePath = "/walk/ł/")))
        assertNull(link(detail = facts.copy(unsupported = true)))
    }

    @Test fun anInvalidAddressNeverFallsBackToAnotherHostOrAnInferredLink() {
        for (base in listOf("", "not a site", "ssh://example.org/", "https:///empty", "https://foo@example.org/",
            "https://example.org:0", "https://example.org:65536/", "https://example.org?x=y", "https://example.org/#x",
            "https://example.org/../", "https://example.org/a%2fb", "https://example.org/%252e%252e/")) {
            assertFalse(base, PostLinks.validSite(base))
            assertNull(base, link(site = profile.copy(siteUrl = base)))
        }
        for (bad in listOf("//elsewhere.test", "/%2Fevil", "/..", "/.%2e", "/x/%252e%252e", "/a%5Cb", "/a//b",
            "/a?b", "/a#b", "/bad\u0000", "/%09", "file:///a", "https://example.org", "/x/%FF", "/:title/")) {
            assertNull(bad, link(detail = facts.copy(overridePath = bad)))
            assertNull(bad, link(site = profile.copy(permalink = "$bad/{slug}")))
        }
        for (bad in listOf(".", "..", "", "/path", "foo\\bar", "\n", "%2F", "{year}", "\uD800")) {
            assertNull(bad, link(detail = facts.copy(slug = bad)))
        }
        for (bad in listOf("posts/{slug}", "/{title}/", "/{slug}/{other}/", "/blog/", "/{slug", "/{slug}}")) {
            assertFalse(bad, PostLinks.validPattern(bad))
            assertNull(bad, link(site = profile.copy(permalink = bad)))
        }
    }
}
