package pl.rycerz.wpisnik.core.post

import kotlinx.serialization.Serializable
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Image
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.git.isSha256
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.core.site.folder
import pl.rycerz.wpisnik.core.site.valid

/** The digest identifies the encoded file. A null placement keeps this photo in the strip. */
@Serializable
data class DraftPhoto(
    val sha256: String,
    val extension: String,
    val description: String = "",
    val placement: PhotoTarget? = null,
)

@Serializable
data class PhotoTarget(val rule: MediaRule, val name: String) {
    /** As the image line in the text spells it. */
    val address: String get() = PostPhotos.address(this)
}

data class PreparedPhoto(
    val path: String, val url: String, val sha256: String, val extension: String, val beside: Boolean,
) {
    fun atPost(postPath: String): String =
        if (beside) PostFiles.join(postPath.substringBeforeLast('/', ""), path.substringAfterLast('/')) else path
}

object PostPhotos {
    /** A literal image inside this site's media layout, resolved by the same rules as the editor. */
    fun localImagePath(post: String, media: MediaRule, url: String): String? =
        SourceImages(post, media).localPath(url)

    /** What a stored post can hold. The writer's own limit is a setting. Git LFS uploads at most as many at once. */
    const val LIMIT = 100
    private val numbered = Regex("[a-z0-9]+(?:-[a-z0-9]+)*-[1-9][0-9]{0,5}")
    private val parser = Parser.builder().build()
    private val breaks = Regex("[\\p{Cc}\\u2028\\u2029]+")

    data class Placed(val draft: PostDraft, val cursor: Int)
    internal data class Content(val suffix: String, val files: List<PreparedPhoto>)

    /** [used] includes relative repository paths and public URLs (starting with /) reserved by other posts. */
    fun place(profile: SiteProfile, draft: PostDraft, indices: List<Int>, spot: PictureSpot,
        used: Set<String> = emptySet()): Placed {
        require(indices.isNotEmpty() && indices.all { it in draft.photos.indices })
        require(draft.photos.size <= LIMIT)
        val body = PostRules.splitHashtags(draft.text).body
        val folder = profile.folder(draft.folder)
        val title = draft.title?.takeIf { it.isNotBlank() } ?: PostRules.autoTitle(body,
            folder.titleLimit ?: PostRules.DEFAULT_TITLE_LIMIT)
        val names = draft.photos.mapNotNullTo(mutableListOf()) { it.placement }
        val updated = draft.photos.toMutableList()
        val lines = indices.map { index ->
            val photo = updated[index]
            require(photo.placement == null)
            val target = target(photo, profile.media, PostRules.slug(title), used, names)
            names.add(target)
            updated[index] = photo.copy(placement = target)
            image(photo, target)
        }
        val change = requireNotNull(PostPictures.insert(draft.text, spot, lines))
        return Placed(draft.copy(text = change.text, photos = updated), change.cursor)
    }

    /**
     * Returns a new photo from its line to the end of the strip, with the description the line has now. Null when it is
     * not a photo of this draft, or when another line still shows it. The same photo added twice can go one by one.
     */
    fun takeBack(draft: PostDraft, line: PictureLine): PostDraft? {
        val index = draft.photos.indexOfFirst { it.placement?.address == line.url }
        if (index < 0) return null
        val text = PostPictures.remove(draft.text, line).text
        if (line.url in images(text) && draft.photos.count { it.placement?.address == line.url } < 2) return null
        val photo = draft.photos[index].copy(description = line.description, placement = null)
        return draft.copy(text = text, photos = draft.photos.filterIndexed { i, _ -> i != index } + photo)
    }

    /** Only actual Markdown images keep inline uploads alive. Code and ordinary links do not. */
    fun referenced(draft: PostDraft): List<DraftPhoto> {
        if (draft.photos.none { it.placement != null }) return draft.photos
        val urls = images(draft.text).toSet()
        return draft.photos.filter { it.placement == null || it.placement.address in urls }
    }

    /** Keep placed names while a draft can restore the image line, even after a folder or URL change. */
    fun reservations(draft: PostDraft): Set<String> = buildSet {
        for (photo in draft.photos) {
            val target = photo.placement ?: continue
            if (target.rule.naming == "slug-n") {
                add(target.path())
                add(target.address)
            }
        }
    }

    internal fun render(profile: SiteProfile, draft: PostDraft, post: PostFile.NewPost, path: String,
        used: Set<String>): Content = render(profile, draft, post.body, post.title, path, used)

    internal fun render(profile: SiteProfile, draft: PostDraft, body: String, title: String, path: String,
        used: Set<String>): Content {
        if (draft.photos.isEmpty()) return Content("", emptyList())
        require(draft.photos.size <= LIMIT)
        val reserved = draft.photos.mapNotNullTo(mutableListOf()) { it.placement }
        val inline = images(body)
        val files = linkedMapOf<String, PreparedPhoto>()
        val publicFiles = mutableMapOf<String, String>()
        val strip = mutableListOf<String>()
        val destinations = mutableListOf<String>()
        val slug = PostRules.slug(title)
        for (photo in draft.photos) {
            require(valid(photo))
            val placed = photo.placement
            if (placed != null) {
                require(placed.validFor(photo))
                if (placed.address !in inline) continue
            }
            val target = placed ?: target(photo, profile.media, slug, used, reserved)
            if (placed == null) {
                reserved.add(target)
                strip.add(image(photo, target))
                destinations.add(target.address)
            }
            val file = PreparedPhoto(target.path(), target.address, photo.sha256, photo.extension,
                target.rule.naming == "beside-post")
            val resolved = file.copy(path = file.atPost(path))
            require(resolved.path != path && resolved.path.length <= 2048)
            val digest = publicFiles.put(file.url, photo.sha256)
            require(digest == null || digest == photo.sha256)
            val previous = files.put(resolved.path, resolved)
            require(previous == null || previous == resolved)
        }
        if (strip.isEmpty()) return Content("", files.values.toList())
        val suffix = gap(body) + strip.joinToString("\n") + "\n"
        // Do not accidentally append photos inside an unclosed code fence or HTML block.
        require(images(body + suffix) == inline + destinations)
        return Content(suffix, files.values.toList())
    }

    /** Local references in an unfinished edit, including a deletion whose draft was never rendered. */
    fun localImages(post: String, media: MediaRule, draft: PostDraft): Set<String> {
        val placed = draft.photos.mapNotNullTo(hashSetOf()) { it.placement?.address }
        val source = SourceImages(post, media)
        return images(draft.text).filterNot { it in placed }.mapNotNullTo(linkedSetOf(), source::localPath)
    }

    fun images(body: String): List<String> = buildList {
        parser.parse(body).accept(object : AbstractVisitor() {
            override fun visit(image: Image) { add(image.destination) }
        })
    }

    internal fun gap(text: String, before: Boolean = false): String {
        if (text.isEmpty()) return ""
        val boundary = if (before) text.take(4) else text.takeLast(4)
        val normalized = boundary.replace("\r\n", "\n").replace('\r', '\n')
        val adjacent = if (before) normalized.takeWhile { it == '\n' } else normalized.takeLastWhile { it == '\n' }
        return "\n".repeat(2 - adjacent.length.coerceAtMost(2))
    }

    private fun image(photo: DraftPhoto, target: PhotoTarget) = image(photo.description, target.address)

    internal fun image(caption: String, url: String): String {
        require(Charsets.UTF_8.newEncoder().canEncode(caption))
        val description = breaks.replace(caption, " ")
        val alt = buildString {
            for (char in description) {
                if (char in '!'..'~' && !char.isLetterOrDigit()) append('\\')
                append(char)
            }
        }
        return "![$alt]($url)"
    }

    fun valid(photo: DraftPhoto) =
        isSha256(photo.sha256) && (photo.extension == "webp" || photo.extension == "gif")

    val extensions = setOf("jpg", "jpeg", "webp", "png", "gif", "avif", "heic", "heif", "apng")
    fun isPhoto(path: String) = path.substringAfterLast('.', "").lowercase() in extensions

    fun usable(rule: MediaRule): Boolean = rule.valid() && '%' !in rule.urlPrefix &&
        Charsets.UTF_8.newEncoder().run { canEncode(rule.folder) && canEncode(rule.urlPrefix) }

    private fun target(photo: DraftPhoto, rule: MediaRule, slug: String,
        used: Set<String>, reserved: List<PhotoTarget>): PhotoTarget {
        require(valid(photo) && usable(rule))
        if (rule.naming != "slug-n") return PhotoTarget(rule, photo.hashName(rule))
        val names = reserved.filter { it.rule.folder == rule.folder || it.rule.urlPrefix == rule.urlPrefix }
            .mapTo(mutableSetOf()) { it.name }
        val prefix = rule.encodedPrefix()
        for (number in 1..999999) {
            val name = "$slug-$number." + photo.extension
            if (name !in names && PostFiles.join(rule.folder, name) !in used && prefix + name !in used) {
                return PhotoTarget(rule, name)
            }
        }
        throw IllegalArgumentException("No available photo name")
    }

    private fun DraftPhoto.hashName(rule: MediaRule): String {
        val file = "$sha256.$extension"
        if (rule.naming != "sha256-sharded") return file
        return sha256.take(6).chunked(2).joinToString("/") + "/" + file
    }

    private fun PhotoTarget.validFor(photo: DraftPhoto): Boolean {
        if (!usable(rule)) return false
        if (rule.naming != "slug-n") return name == photo.hashName(rule)
        return name.length <= 72 && name.endsWith("." + photo.extension) &&
            numbered.matches(name.substringBeforeLast('.'))
    }

    private fun PhotoTarget.path(): String = PostFiles.join(rule.folder, name)

    internal fun address(target: PhotoTarget): String =
        if (target.rule.naming == "beside-post") target.name else target.rule.encodedPrefix() + target.name

    private fun MediaRule.encodedPrefix(): String {
        val prefix = urlPrefix.removeSuffix("/")
        return buildString {
            for (byte in prefix.encodeToByteArray()) {
                val c = (byte.toInt() and 255).toChar()
                if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~/") append(c)
                else append('%').append(byte.toHexString().uppercase())
            }
            append('/')
        }
    }
}
