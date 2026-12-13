package pl.rycerz.wpisnik.core.post

import java.net.URI
import java.net.URISyntaxException
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Image
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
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
        val spans = paragraph.sourceSpans
        if (spans.size !in 1..PostPhotos.LIMIT || spans.first().columnIndex != 0) return null
        val start = spans.first().inputIndex
        if (start > 0 && !body.substring(0, start - 1).substringAfterLast('\n').isBlank()) return null
        val images = ArrayList<ExistingPhoto>(spans.size)
        var node = paragraph.firstChild
        for ((i, span) in spans.withIndex()) {
            if (i > 0) {
                if (node !is SoftLineBreak && node !is HardLineBreak) return null
                node = node.next
            }
            val image = node as? Image ?: return null
            val url = image.destination
            val path = localPath(url) ?: return null
            val line = body.substring(span.inputIndex, span.inputIndex + span.length)
            if (span.columnIndex != 0 || !line.startsWith("![") || !line.endsWith("]($url)") || image.title != null)
                return null
            val alt = image.firstChild
            if (alt != null && (alt !is Text || alt.next != null)) return null
            images.add(ExistingPhoto(path, url, alt?.literal.orEmpty(), line))
            node = node.next
        }
        if (node != null) return null
        return Block(start, spans.last().let { it.inputIndex + it.length }, images)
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
        if (relative.substringAfterLast('.', "").lowercase() !in extensions) return null
        return PostFiles.join(if (beside) post.substringBeforeLast('/', "") else media.folder, relative)
    }

    private companion object {
        val parser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
        val extensions = setOf("jpg", "jpeg", "webp", "png", "gif", "avif", "heic", "heif", "apng")
        val encodedSlash = Regex("%2[fF]")
    }
}
