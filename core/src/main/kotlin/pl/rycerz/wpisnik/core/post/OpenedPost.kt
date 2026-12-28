package pl.rycerz.wpisnik.core.post

import kotlinx.serialization.Serializable
import org.eclipse.jgit.dircache.DirCacheEntry
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.SiteProfile

/** Original media remains in the repository. Only newly imported photos belong to [PostDraft.photos]. */
@Serializable
data class PostEdit(val draft: PostDraft, val strip: List<StripPhoto>)

/** [removed] is a set of candidates. Deletion still requires a reference check on the publication tip. */
class PostUpdate(
    val bytes: ByteArray,
    val photos: List<PreparedPhoto>,
    val retained: Set<String>,
    val removed: Set<String>,
)

/** One verified source, independent of the current branch tip and the phone's clock. */
class OpenedPost private constructor(
    private val profile: SiteProfile,
    private val folder: Folder,
    val entry: TreeEntry,
    private val original: String,
) {
    private val parsed = FrontMatter.parse(original)
    val hasHeader = parsed != null
    private val fields = EditFields(folder, parsed?.frontMatter)
    private val fallbackBom = if (!hasHeader && original.startsWith('\uFEFF')) "\uFEFF" else ""
    private val lines = SourceLines(parsed?.body ?: original.removePrefix(fallbackBom),
        if (original.substringBefore('\n').endsWith('\r')) "\r\n" else "\n")
    private val source = fields.withoutImporterLine(lines.text)
    private val media = SourceImages(entry.path, profile.media)
    private val block = if (hasHeader) media.trailing(source) else null
    private val closing = block?.photos.orEmpty()

    /** The closing block, which opens in the strip, then the site's other pictures from the groups above it. */
    val photos: List<ExistingPhoto> = closing + PostPictures.groups(source).flatMap { it.lines }
        .mapNotNull { media.photo(it, source) }.distinctBy { it.url }
        .filter { photo -> closing.none { it.url == photo.url } }.take(PostPhotos.LIMIT - closing.size)
    val references = media.references(lines.text)
    private val before = block?.let { source.take(it.start) } ?: source
    private val body = if (block != null) before.trimEnd('\n') else before
    private val originalGap = before.substring(body.length)
    private val tail = block?.let { source.substring(it.end) }.orEmpty()
    val acceptsTags = fields.acceptsTags(body)
    val titleLimit = folder.titleLimit
    val initial = PostEdit(fields.fields.copy(text = body + fields.suffix(body)),
        closing.mapIndexed { i, photo -> StripPhoto(i, photo.description) })

    data class Placed(val edit: PostEdit, val cursor: Int)

    /** Null leaves this field as entered. A blank result means there is no prose to generate it from. */
    data class Automatic(val title: String?, val description: String?)

    fun automatic(draft: PostDraft): Automatic = fields.automatic(draft, fields.split(body, draft.text))

    private fun imageLine(item: StripPhoto): String {
        val photo = requireNotNull(photos.getOrNull(item.original))
        return if (item.description == photo.description) photo.line else PostPhotos.image(item.description, photo.url)
    }

    /** After placing an image its Markdown is ordinary editable body text. */
    fun place(edit: PostEdit, index: Int, spot: PictureSpot): Placed {
        require(index in edit.strip.indices)
        val text = edit.draft.text
        val change = requireNotNull(PostPictures.insert(text, spot, listOf(imageLine(edit.strip[index]))))
        require(fields.split(body, change.text).tags == fields.split(body, text).tags)
        return Placed(PostEdit(edit.draft.copy(text = change.text), edit.strip.filterIndexed { i, _ -> i != index }),
            change.cursor)
    }

    /** Moves any picture of this post from its line to the end of the strip. Null when the strip cannot take it. */
    fun takeBack(edit: PostEdit, line: PictureLine): PostEdit? {
        PostPhotos.takeBack(edit.draft, line)?.let { return edit.copy(draft = it) }
        val index = photos.indices.firstOrNull { i -> photos[i].url == line.url && edit.strip.none { it.original == i } }
            ?: return null
        if (edit.strip.size + edit.draft.photos.size >= PostPhotos.LIMIT) return null
        return PostEdit(edit.draft.copy(text = PostPictures.remove(edit.draft.text, line).text),
            edit.strip + StripPhoto(index, line.description))
    }

    /** Existing strip items that were moved into the prose still occupy a slot. */
    fun photoCount(edit: PostEdit): Int {
        val inStrip = edit.strip.mapTo(hashSetOf()) { it.original }
        val inline = PostPhotos.images(edit.draft.text)
        return photos.indices.count { it in inStrip || photos[it].url in inline } + edit.draft.photos.size
    }

    /** Return null for no change. Never regenerate a path or a date from edited content. */
    fun render(edit: PostEdit, used: Set<String> = emptySet()): PostUpdate? {
        val draft = edit.draft
        require(draft.folder == folder.path && !draft.awaitingSetup)
        if (edit == initial) return null
        require(edit.strip.size + draft.photos.size <= PostPhotos.LIMIT)
        require(edit.strip.map { it.original }.distinct().size == edit.strip.size)
        require(draft.text.hasPairedSurrogates() && '\r' !in draft.text)
        val split = fields.split(body, draft.text)
        val inline = PostPhotos.images(split.body)
        if (draft.photos.isNotEmpty()) {
            // A strip photo moved into the body still takes a place until its image is deleted.
            val inStrip = edit.strip.mapTo(hashSetOf()) { it.original }
            val places = photos.indices.count { it in inStrip || it < closing.size && photos[it].url in inline }
            require(places + draft.photos.size <= PostPhotos.LIMIT)
        }
        val header = fields.patch(draft, split)
        val newTitle = draft.title?.takeUnless { it.isBlank() }
            ?: PostRules.autoTitle(split.body, folder.titleLimit ?: PostRules.DEFAULT_TITLE_LIMIT)
        val reserved = inline.mapNotNullTo(mutableSetOf(), media::localPath)
        val additions = PostPhotos.render(profile, draft, split.body, newTitle, entry.path,
            used + references + photos.map { it.url } + reserved + inline)
        val newBody = assemble(split.body, edit.strip, additions.suffix)
        val expected = PostPhotos.images(split.body + additions.suffix)
        val stripUrls = edit.strip.map { photos[it.original].url }
        require(PostPhotos.images(newBody) == inline + stripUrls + expected.drop(inline.size)) {
            "The image block would not render as images"
        }
        val text = buildString {
            append(fallbackBom)
            append(header)
            if (header.isNotEmpty() && !header.endsWith('\n') && newBody.isNotEmpty()) {
                append(if (header.substringBefore('\n').endsWith('\r')) "\r\n" else "\n")
            }
            append(lines.restore(newBody))
        }
        if (text == original) return null
        val remaining = media.references(newBody)
        require(additions.files.none { it.path == entry.path })
        val supplied = additions.files.mapTo(mutableSetOf()) { it.path }
        return PostUpdate(text.encodeToByteArray(throwOnInvalidSequence = true), additions.files,
            remaining - supplied, references - remaining - supplied)
    }

    private fun assemble(prose: String, strip: List<StripPhoto>, added: String): String {
        val extra = added.removePrefix(PostPhotos.gap(prose)).removeSuffix("\n")
        val images = strip.map(::imageLine) + listOfNotNull(extra.takeIf { it.isNotEmpty() })
        if (images.isEmpty()) {
            if (block == null || prose.isEmpty()) return prose
            return prose + tail
        }
        val gap = when {
            block == null -> PostPhotos.gap(prose)
            prose == body -> originalGap
            prose.isEmpty() -> ""
            // A blank line containing spaces may have been part of the prose. If it
            // was erased, one remaining newline would join the image to a paragraph.
            originalGap.isNotEmpty() && (prose + originalGap).dropLast(1).substringAfterLast('\n').isBlank() -> originalGap
            else -> PostPhotos.gap(prose)
        }
        val after = if (block == null) "\n" else tail
        return prose + gap + images.joinToString("\n") + after
    }

    companion object {
        fun open(profile: SiteProfile, entry: TreeEntry, bytes: ByteArray): OpenedPost {
            require(entry.isFile)
            require(Publishers.blobId(bytes) == entry.blobId)
            require(entry.path.hasPairedSurrogates() && entry.path.none { it.isISOControl() || it == '\\' })
            DirCacheEntry(entry.path)
            val owner = requireNotNull(PostFiles.owner(entry.path, profile.folders.map { it.path }))
            val folder = profile.folders.single { it.path == owner }
            return OpenedPost(profile, folder, entry, requireNotNull(FrontMatter.decode(bytes)))
        }
    }
}
