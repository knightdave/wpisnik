package pl.rycerz.wpisnik.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.parser.Parser
import org.commonmark.renderer.text.CoreTextContentNodeRenderer
import org.commonmark.renderer.text.TextContentRenderer
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.FrontMatter
import pl.rycerz.wpisnik.core.post.PostDate
import pl.rycerz.wpisnik.core.post.PostLinkFacts
import pl.rycerz.wpisnik.core.post.PostLinks
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.core.post.PostRules
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.PostKeys
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.core.site.hides
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.text.Normalizer

/** Only this phone's confirmed deliveries supply a preview. Neither a URL nor matching Markdown is enough. */
@Serializable
data class LocalPhotoRef(val path: String, val blob: String, val sha256: String) {
    fun photo() = DraftPhoto(sha256, path.substringAfterLast('.'))
}

@Serializable
data class PostMeta(
    val path: String,
    val blobId: String,
    val title: String?,
    val text: String,
    val date: Long?,
    val language: String?,
    val tags: List<String>,
    val photos: Int,
    val draft: Boolean,
    val downloaded: Boolean = true,
    val thumbnail: LocalPhotoRef? = null,
    val link: PostLinkFacts? = null,
    val cover: TreeEntry? = null,
    val images: List<TreeEntry> = emptyList(),
) {
    fun publicAddress(profile: SiteProfile): String? =
        link?.takeIf { downloaded }?.let { PostLinks.address(profile, path, it, draft) }
}

internal const val TIMELINE_TEXT_LIMIT = 512

/** Prefer the site's exact title, including one generated from the opening words. The fallback is display only. */
fun PostMeta.headline(): String {
    if (!downloaded) return path.substringAfterLast('/')
    title?.takeIf { it.isNotBlank() }?.let { return it }
    val limit = PostRules.DEFAULT_TITLE_LIMIT
    val line = text.trimStart().take(limit + 1).takeWhile { it !in "\r\n" }
    val sentence = line.takeWhile { it !in ".!?" }.ifEmpty { line }
    return if (sentence.length > limit) sentence.cut(limit - 3).trimEnd() + "..." else sentence.trimEnd()
}

/** When the headline comes from the body, read the note as one continuous passage. */
fun PostMeta.isNote(): Boolean = title.isNullOrBlank() || text.startsWith(title) ||
    (title.length > 3 && title.endsWith("...") && text.startsWith(title.dropLast(3)))

/**
 * The accessible row text: a separate title, else the text cut to [noteLimit] units, ending in three dots
 * when the cut shortened it.
 */
fun PostMeta.rowText(noteLimit: Int = 200): String = if (isNote()) text.cut(noteLimit).marked(text) else checkNotNull(title)

/** Skip an opening sentence already shown in full. Keep the whole preview if the title cuts into a word. */
internal fun String.afterHeadline(headline: String): String {
    if (headline.isEmpty() || !startsWith(headline)) return this
    var end = headline.length
    while (end < length && this[end] in ".!?…") end++
    if (end == length) return ""
    if (!this[end].isWhitespace()) return this
    if (end == headline.length && headline.last() !in ".!?…" && this[end] !in "\r\n") return this
    return substring(end).trimStart()
}

/** The first 160 units of the text, the one line under a title, ending in three dots when the cut shortened it. */
fun PostMeta.excerpt(): String = text.cut(160).marked(text)

/** A cut that shortened [whole] ends in three dots after its trailing whitespace is trimmed. */
private fun String.marked(whole: String): String = if (length < whole.length) trimEnd() + "..." else this

/** At most [units] UTF-16 units, never ending inside a surrogate pair. */
private fun String.cut(units: Int): String {
    if (length <= units) return this
    val splitPair = this[units - 1].isHighSurrogate() && this[units].isLowSurrogate()
    return substring(0, if (splitPair) units - 1 else units)
}

/** A generation's cached blob facts and the last projection of its listed folders. */
class PostCache(private var file: File, private val keepPreview: (DraftPhoto) -> Unit = {}) {
    @Volatile internal var rebuiltGeneration: String? = null
        private set

    internal fun reproject(target: File, publisher: Publisher, profile: SiteProfile): PostCache =
        PostCache(target).also { next ->
            // The new filter may omit a post sent by this phone. Reuse its facts by blob id,
            // then check paths and thumbnail identities against the newly fetched tree.
            val saved = snapshot()
            val blobs = saved.posts.mapTo(HashSet()) { it.blobId }
            next.current = saved.copy(facts = saved.facts.filterKeys { it in blobs })
            next.update(publisher, profile)
        }

    internal fun keepList(target: File) {
        PostCache(target).save(snapshot())
    }

    /** Keep Home and ongoing searches subscribed when identical content moves to a smaller cache. */
    @Synchronized
    internal fun adopt(rebuilt: PostCache, generation: String) {
        file = rebuilt.file
        current = checkNotNull(rebuilt.current)
        rebuiltGeneration = generation
        snapshots.update { it + 1 }
    }

    @Volatile private var current: CacheSnapshot? = null
    private val snapshots = MutableStateFlow(0L)

    /** Increases whenever [update] installs a new snapshot, whoever called it. */
    val changes: StateFlow<Long> = snapshots.asStateFlow()

    fun posts(): List<PostMeta> = snapshot().posts

    /**
     * Each downloaded post with the date in its folder's own date field, newest first. [PostMeta.link] can hold another
     * field's date. A post without this field keeps its place with an empty text.
     */
    internal fun dates(profile: SiteProfile): List<Pair<String, String>> {
        val saved = snapshot()
        val keys = profile.folders.filter { it.listed }
            .associate { folder -> folder.path to folder.template.firstOrNull { it.kind == "date" }?.key }
        val folders = keys.keys.toList()
        return saved.posts.mapNotNull { post ->
            val key = keys[PostFiles.owner(post.path, folders)] ?: return@mapNotNull null
            saved.facts[post.blobId]?.takeIf { it.downloaded }?.let { post.path to it.values[key]?.scalar.orEmpty() }
        }
    }

    // Choosing a photo name must not need the repository lease held by a network operation.
    // A cold cache without a listing still has its known post paths. The sender checks every
    // destination against the current tree, even when the cached listing is incomplete.
    internal fun knownPaths(): Set<String> = snapshot().let { saved ->
        saved.paths.ifEmpty { saved.posts.mapTo(HashSet()) { it.path } }
    }

    /** A conflict can reveal a new file without delivering a post. Keep that name for the next edit. */
    @Synchronized
    internal fun rememberPaths(paths: Set<String>) {
        val previous = snapshot()
        if (previous.paths != paths) save(previous.copy(paths = paths))
    }

    @Synchronized
    fun update(
        publisher: Publisher, profile: SiteProfile,
        delivered: Map<Pair<String, String>, LocalPhotoRef> = emptyMap(),
    ): List<PostMeta> {
        // Keep facts even when a path disappears: the same blob can return under a new path.
        val previous = snapshot()
        if (!publisher.hasLocalTip()) return previous.posts
        val facts = previous.facts.toMutableMap()
        val folders = profile.folders.filter { it.listed }
        val folderPaths = folders.map { it.path }
        val foldersByPath = folders.associateBy { it.path }
        val tree = publisher.list()
        val local = previous.posts.mapNotNull { post ->
            post.thumbnail?.let { (post.path to post.blobId) to it }
        }.toMap() + delivered
        val present = tree.asSequence().filter { it.mode == 0x81A4 }.associateBy { it.path }
        val entries = folders.asSequence()
            .flatMap { PostFiles.of(tree, it.path).asSequence() }
            .distinctBy { it.path }
        val rows = mutableListOf<PostMeta>()
        for (entry in entries) {
            val owner = checkNotNull(PostFiles.owner(entry.path, folderPaths))
            var blob = facts.getOrPut(entry.blobId) {
                // A concurrent sync changed this path. Keep the last complete projection.
                readFacts(publisher, entry) ?: return previous.posts
            }
            // Older caches have only the search rendering. Build a preview once from the local
            // blob on refresh, keeping the saved words if a partial checkout lacks that blob.
            if (blob.downloaded && (blob.preview == null || (blob.photos > 0 && blob.imageUrls == null))) {
                val localBlob = readFacts(publisher, entry)
                if (localBlob != null && localBlob.downloaded) {
                    facts[entry.blobId] = localBlob
                    blob = localBlob
                }
            }
            val key = entry.path to entry.blobId
            val preview = local[key]?.takeIf { blob.photos > 0 && present[it.path]?.blobId == it.blob }
            val row = blob.project(entry, foldersByPath.getValue(owner), profile, present)
            rows += if (preview == null) row else row.copy(thumbnail = preview)
        }
        // A missing tracking ref makes list() return empty, even when the last readable revision had posts.
        if (rows.isEmpty() && !publisher.hasLocalTip()) return previous.posts
        val posts = rows.sortedWith(compareByDescending<PostMeta> { it.date }.thenBy { it.path })
        if (delivered.isNotEmpty()) for (post in posts) {
            if (post.thumbnail != null && (post.path to post.blobId) in delivered) keepPreview(post.thumbnail.photo())
        }
        save(CacheSnapshot(facts, posts, tree.mapTo(HashSet()) { it.path }))
        snapshots.update { it + 1 }
        return posts
    }

    private fun save(next: CacheSnapshot) {
        // On write failure the previous file is still usable, but this instance serves fresh rows.
        try {
            atomicWrite(file, Json.encodeToString(next).encodeToByteArray())
        } catch (_: SecurityException) {
            // File access denied before the rename.
        }
        current = next
    }

    fun search(query: String): List<PostMeta> {
        val words = fold(query).split(wordSeparator).map { it.removePrefix("#") }.filter { it.isNotEmpty() }
        val saved = snapshot()
        if (words.isEmpty()) return saved.posts
        return saved.posts.filter { post ->
            // Search the original rendering, including image descriptions and link destinations.
            val text = saved.facts[post.blobId]?.text ?: post.text
            val searchable = fold(listOfNotNull(post.title, text).plus(post.tags).joinToString(" "))
            words.all { it in searchable }
        }
    }

    private fun snapshot(): CacheSnapshot = current ?: synchronized(this) {
        current ?: (load() ?: CacheSnapshot(emptyMap(), emptyList())).also { current = it }
    }

    private fun load(): CacheSnapshot? = try {
        val path = file.toPath()
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            Json.decodeFromString<CacheSnapshot>(Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true))
        } else null
    } catch (_: SerializationException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

@Serializable
private data class CacheSnapshot(
    val facts: Map<String, BlobFacts>,
    val posts: List<PostMeta>,
    val paths: Set<String> = emptySet(),
)

@Serializable
private data class FrontMatterValue(val scalar: String?, val list: List<String>?, val style: String?)

private fun FrontMatter.values() = keys.associateWith { key ->
    FrontMatterValue(scalar(key), list(key), style(key))
}

/** Compute previews from what the folder actually writes, including its date format and offset. */
internal fun previewFacts(folder: Folder, text: String): PostLinkFacts? {
    val header = FrontMatter.parse(text)?.frontMatter ?: return null
    return header.values().linkFacts(folder)
}

private fun Map<String, FrontMatterValue>.linkFacts(folder: Folder): PostLinkFacts {
    val dateKey = folder.template.firstOrNull { it.kind == "date" }?.key
    val date = (dateKey?.let(::get) ?: PostKeys.DATE.firstNotNullOfOrNull(::get))?.scalar
    val overrides = listOfNotNull(get("url"), get("permalink")).map { it.scalar }.distinct()
    return PostLinkFacts(
        date = date,
        slug = get("slug")?.scalar,
        overridePath = overrides.singleOrNull(),
        categorized = "category" in this || "categories" in this,
        unsupported = null in overrides || overrides.size > 1 || "slug" in this && get("slug")?.scalar == null,
    )
}

@Serializable
private data class BlobFacts(
    val values: Map<String, FrontMatterValue>,
    val text: String,
    val photos: Int,
    val frontMatterRead: Boolean,
    val downloaded: Boolean,
    val preview: String? = null,
    val imageUrls: List<String>? = null,
) {
    fun project(entry: TreeEntry, folder: Folder, profile: SiteProfile, present: Map<String, TreeEntry>): PostMeta {
        if (!downloaded) {
            return PostMeta(entry.path, entry.blobId, entry.path.substringAfterLast('/'), "", null, null,
                emptyList(), 0, draft = false, downloaded = false)
        }
        fun value(kind: String, defaults: List<String>, preferredFallback: String? = null): FrontMatterValue? {
            if (!frontMatterRead) return null
            val templateKey = folder.template.firstOrNull { it.kind == kind }?.key
            val candidates = sequenceOf(templateKey, preferredFallback).filterNotNull() + defaults.asSequence()
            return candidates.firstNotNullOfOrNull(values::get)
        }
        val draft = folder.draft?.let { rule ->
            val field = values[rule.key]
            rule.hides(field?.scalar, field?.style)
        } ?: false
        // Snapshots from before public links already store all front matter values. Reproject
        // them with the current folder settings without downloading the post again.
        val link = if (frontMatterRead) values.linkFacts(folder) else null
        fun image(url: String): TreeEntry? = PostPhotos.localImagePath(entry.path, profile.media, url)?.let(present::get)
        val cover = coverFields.firstNotNullOfOrNull { key -> values[key]?.scalar?.let(::image) }
        return PostMeta(
            cover = cover,
            images = imageUrls.orEmpty().asSequence().mapNotNull(::image).filter { it != cover }.distinct().take(3).toList(),
            link = link,
            path = entry.path,
            blobId = entry.blobId,
            title = value("title", PostKeys.TITLE)?.scalar,
            text = preview ?: text,
            date = link?.date?.let(PostDate::parse)?.instant?.let {
                try { it.toEpochMilli() } catch (_: ArithmeticException) { null }
            },
            language = value("language", PostKeys.LANGUAGE, folder.languageKey)?.scalar,
            tags = value("tags", PostKeys.TAGS)?.list.orEmpty(),
            photos = photos,
            draft = draft,
        )
    }
}

private val coverFields = listOf("cover", "coverImage", "coverImage.src", "image", "featured_image", "heroImage", "thumbnail")
private val markdown = Parser.builder().build()
private val plainText = TextContentRenderer.builder().build()
private val previewText = TextContentRenderer.builder().nodeRendererFactory { context ->
    object : CoreTextContentNodeRenderer(context) {
        override fun visit(image: Image) = Unit
        override fun visit(link: Link) = visitChildren(link)
    }
}.build()
private val combiningMarks = Regex("\\p{M}+")
private val wordSeparator = Regex("[\\s\\p{Z}]+")

private fun fold(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
    .replace(combiningMarks, "").replace('ł', 'l')

private fun readFacts(publisher: Publisher, entry: TreeEntry): BlobFacts? {
    val bytes = try {
        publisher.read(entry.path)
    } catch (_: GitError.NotLocal) {
        null
    } ?: return BlobFacts(emptyMap(), "", 0, frontMatterRead = false, downloaded = false)

    if (Publishers.blobId(bytes) != entry.blobId) return null

    val decoded = FrontMatter.decode(bytes)
    val parsed = decoded?.let(FrontMatter::parse)
    val values = parsed?.frontMatter?.values().orEmpty()
    val body = markdown.parse(parsed?.body ?: decoded ?: bytes.decodeToString())
    var photos = 0
    val imageUrls = linkedSetOf<String>()
    var linked = false
    body.accept(object : AbstractVisitor() {
        override fun visit(link: Link) {
            linked = true
            visitChildren(link)
        }

        override fun visit(image: Image) {
            photos++
            // The profile can change. Keep a bounded set of destinations and resolve against each new tree.
            if (imageUrls.size < PostPhotos.LIMIT && image.destination.length <= 2048) imageUrls.add(image.destination)
            visitChildren(image)
        }
    })
    val text = plainText.render(body).trim()
    // Keep only enough prose for the longest row plus a character to detect truncation.
    val prose = if (linked || photos > 0) previewText.render(body).trim() else text
    return BlobFacts(values, text, photos, parsed != null, downloaded = true, preview = prose.cut(TIMELINE_TEXT_LIMIT + 2),
        imageUrls = if (photos == 0) null else imageUrls.toList())
}
