package pl.rycerz.wpisnik.core.post

import java.net.URI
import java.net.URISyntaxException
import org.commonmark.node.Paragraph
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.PostFiles

/** Evidence from the opened source. Only [StripPhoto] below is edited and saved with the draft. */
data class ExistingPhoto(val path: String, val url: String, val description: String, val line: String)

@kotlinx.serialization.Serializable
data class StripPhoto(val original: Int, val description: String)

internal class SourceImages(private val post: String, private val media: MediaRule) {
    class Block(val start: Int, val end: Int, val photos: List<ExistingPhoto>)

    /** Interpret the final top-level paragraph as a unit. Never pull an image out of a larger construct. */
    fun trailing(body: String): Block? {
        val paragraph = parser.parse(body).lastChild as? Paragraph ?: return null
        val group = PostPictures.group(paragraph, body) ?: return null
        if (group.lines.size > PostPhotos.LIMIT) return null
        if (group.start > 0 && !body.substring(0, group.start - 1).substringAfterLast('\n').isBlank()) return null
        return Block(group.start, group.end, group.lines.map { photo(it, body) ?: return null })
    }

    /** Null for an address outside this site's media. */
    fun photo(line: PictureLine, body: String): ExistingPhoto? = localPath(line.url)?.let {
        ExistingPhoto(it, line.url, line.description, body.substring(line.start, line.end))
    }

    fun references(body: String): Set<String> = PostPhotos.images(body).mapNotNullTo(linkedSetOf(), ::localPath)

    /** Map only literal local paths under this site's media convention. A URL is never fetched directly. */
    fun localPath(url: String): String? {
        if (!PostPhotos.usable(media) || encodedSlash.containsMatchIn(url)) return null
        val uri = try { URI(url) } catch (_: URISyntaxException) { return null }
        if (uri.rawPath != url || url.startsWith("//")) return null
        val path = uri.path ?: return null
        if (path.any { it.isISOControl() || it == '\\' || it == '\uFFFD' || it == '%' }) return null
        val beside = media.naming == "beside-post"
        val relative = if (beside) path.removePrefix("./") else {
            val prefix = media.urlPrefix.removeSuffix("/") + "/"
            if (!path.startsWith(prefix)) return null
            path.removePrefix(prefix)
        }
        if (relative.split('/').any { it.isEmpty() || it == "." || it == ".." || it.equals(".git", true) })
            return null
        if (!PostPhotos.isPhoto(relative)) return null
        return PostFiles.join(if (beside) post.substringBeforeLast('/', "") else media.folder, relative)
    }

    private companion object {
        val parser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
        val encodedSlash = Regex("%2[fF]")
    }
}
