package pl.rycerz.wpisnik

import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile

private val astroTemplate = listOf(
    Field("title", "title", "double"),
    Field("description", "description", "double"),
    Field("pubDate", "date", "plain iso-offset"),
)

// Keep this literal in step with astroWorkedExample and workedExampleMedia in core.
val workedExample = SiteProfile("astro", listOf(
    Folder("src/content/pleroma", true, "yaml", listOf(
        Field("title", "title", "plain"),
        Field("description", "description", "single"),
        Field("publishDate", "date", "single iso-millis-z"),
        Field("language", "language", "plain"),
        Field("tags", "tags", "block plain"),
        Field("draft", "draft", "plain", "false"),
        Field("author", "constant", "plain", "Ola"),
    ), "{slug}.md", false, 60, null, "language", listOf("pl", "en"), true, true),
    Folder("src/content/post", true, "yaml", listOf(
        Field("title", "title", "double"),
        Field("description", "description", "double"),
        Field("publishDate", "date", "double iso-millis-z"),
        Field("tags", "tags", "inline double"),
        Field("author", "constant", "double", "Ola"),
        Field("language", "language", "double"),
    ), "{slug}.md", false, 60, null, "language", listOf("en", "pl"), true, true),
    Folder("src/content/tag", false, "yaml", astroTemplate, "{slug}.md", false, titleLimit = null,
        draft = null, languageKey = null, languages = emptyList(), languageAsTag = false, detected = false),
), "src/content/post", MediaRule("public/media", "/media", "sha256-sharded"), null, "/blog/{slug}/")
