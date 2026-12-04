package pl.rycerz.wpisnik.core.site

import kotlinx.serialization.Serializable

@Serializable
data class DetectRule(val all: List<String>, val none: List<String> = emptyList())

@Serializable
data class Preset(
    val generator: String,
    val detect: List<DetectRule>,
    val postFolders: List<String>,
    val preferredFolders: List<String>,
    val format: String,
    val draft: DraftRule,
    val draftNative: Boolean,
    val tagsKey: String?,
    val fileName: String,
    val bundleMedia: Boolean,
    val media: MediaRule?,
    val permalink: String?,
    val template: List<Field>,
)

object Presets {
    private val draft = DraftRule("draft", "true", "false")
    private val title = Field("title", "title", "double")
    private val date = Field("date", "date", "plain iso-offset")
    private val draftField = Field("draft", "draft", "plain")
    private val tags = Field("tags", "tags", "inline double")

    val all: List<Preset> = listOf(
        Preset(
            generator = "astro",
            detect = listOf(DetectRule(listOf("astro.config.*"))),
            postFolders = listOf("src/content/*", "src/pages/blog", "src/data/*"),
            preferredFolders = listOf("src/content/blog", "src/content/post", "src/content/posts"),
            format = "yaml",
            draft = draft,
            draftNative = false,
            tagsKey = null,
            fileName = "{slug}.md",
            bundleMedia = false,
            media = MediaRule("public/images", "/images", "slug-n"),
            permalink = "/blog/{slug}/",
            template = listOf(title, Field("description", "description", "double"), date.copy(key = "pubDate")),
        ),
        Preset(
            generator = "hugo",
            detect = listOf(
                DetectRule(listOf("hugo.toml")),
                DetectRule(listOf("hugo.yaml")),
                DetectRule(listOf("hugo.json")),
                DetectRule(listOf("config.toml", "content/"), none = listOf("templates/")),
            ),
            postFolders = listOf("content/posts", "content/post", "content/blog", "content/*"),
            preferredFolders = listOf("content/posts", "content/post", "content/blog"),
            format = "learned",
            draft = draft,
            draftNative = true,
            tagsKey = "tags",
            fileName = "{slug}.md",
            bundleMedia = true,
            media = MediaRule("static/images", "/images", "slug-n"),
            permalink = "/posts/{slug}/",
            template = listOf(title, date, draftField, tags),
        ),
        Preset(
            generator = "zola",
            detect = listOf(DetectRule(listOf("config.toml", "content/", "templates/"))),
            postFolders = listOf("content/blog", "content/posts", "content/*"),
            preferredFolders = listOf("content/blog", "content/posts"),
            format = "toml",
            draft = draft,
            draftNative = true,
            tagsKey = "taxonomies.tags",
            fileName = "{slug}.md",
            bundleMedia = true,
            media = MediaRule("static/images", "/images", "slug-n"),
            permalink = "/blog/{slug}/",
            template = listOf(title, date, draftField, tags.copy(key = "taxonomies.tags")),
        ),
        Preset(
            generator = "jekyll",
            detect = listOf(DetectRule(listOf("_config.yml", "_posts/"))),
            postFolders = listOf("_posts"),
            preferredFolders = listOf("_posts"),
            format = "yaml",
            draft = DraftRule("published", "false", "true"),
            draftNative = true,
            tagsKey = "tags",
            fileName = "{yyyy}-{mm}-{dd}-{slug}.md",
            bundleMedia = false,
            media = MediaRule("assets/images", "/assets/images", "slug-n"),
            permalink = "/{yyyy}/{mm}/{dd}/{slug}.html",
            template = listOf(title, date, tags),
        ),
        Preset(
            generator = "plain",
            detect = emptyList(),
            postFolders = listOf("**"),
            preferredFolders = emptyList(),
            format = "learned",
            draft = draft,
            draftNative = false,
            tagsKey = null,
            fileName = "{slug}.md",
            bundleMedia = false,
            media = null,
            permalink = null,
            template = listOf(title, date),
        ),
    )
}
