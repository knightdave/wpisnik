package pl.rycerz.wpisnik.core.post

import java.time.OffsetDateTime
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.site.PostKeys
import pl.rycerz.wpisnik.core.site.SiteLearn
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.core.site.folder

/** Make a new post from a checked edit. Do not copy the original header or parse its body as a new hashtag line. */
fun OpenedPost.prepareCopy(profile: SiteProfile, edit: PostEdit, time: OffsetDateTime,
    used: Set<String>, knownImages: Set<String>): PostFile.Prepared {
    require(hasHeader && entry.path.endsWith(".md"))
    val update = requireNotNull(render(edit, used))
    val parsed = requireNotNull(FrontMatter.parse(update.bytes.decodeToString(throwOnInvalidSequence = true)))
    val source = profile.folder(edit.draft.folder)
    val folder = source.copy(template = source.template.filterNot { SiteLearn.isIdentifier(it.key) })
    val tagKey = (folder.template.filter { it.kind == "tags" }.map { it.key } + PostKeys.TAGS)
        .firstOrNull { it in parsed.frontMatter.keys }
    val tags = if (tagKey == null) emptyList() else requireNotNull(parsed.frontMatter.list(tagKey))
    val body = if (parsed.body.startsWith("\r\n")) parsed.body.drop(2) else parsed.body.removePrefix("\n")
    val draft = edit.draft.copy(text = body, photos = emptyList())
    val post = PostFile.newPost(folder, draft, time).copy(body = body, tags = tags)
    val supplied = update.photos.mapTo(hashSetOf()) { it.path }
    val images = SourceImages(entry.path, profile.media)
    Parser.builder().build().parse(body).accept(object : AbstractVisitor() {
        override fun visit(image: Image) {
            val url = image.destination
            if (absolute(url)) return
            val path = requireNotNull(images.localPath(url))
            require(path in supplied || path in knownImages)
        }

        override fun visit(link: Link) {
            require(absolute(link.destination) || link.destination.startsWith('/') || link.destination.startsWith('#'))
            visitChildren(link)
        }

        // Raw HTML can hide relative assets that would no longer resolve in a new bundle.
        override fun visit(htmlBlock: HtmlBlock) = throw IllegalArgumentException("Raw HTML in a copy")
        override fun visit(htmlInline: HtmlInline) = throw IllegalArgumentException("Raw HTML in a copy")
    })
    val result = PostFile.prepareCopy(profile.copy(folders = listOf(folder)), draft, post)
    require(result.renderedPath.endsWith(".md"))
    return PostFile.Prepared(result.layout, result.renderedPath, result.bytes, result.message, result.title,
        result.draftRule, update.photos)
}

private fun absolute(url: String): Boolean =
    url.startsWith("https://", true) || url.startsWith("http://", true)
