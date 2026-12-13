package pl.rycerz.wpisnik.core.post

import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.Paragraph
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.PostKeys
import pl.rycerz.wpisnik.core.site.hides

/** The editor can ask the writer to close the block or move the tag paragraph. */
class AmbiguousEditTags : IllegalArgumentException("The tag line is inside an unfinished block")

/** Project editable values once. Fields absent from the source are not inferred from other posts. */
internal class EditFields(private val folder: Folder, private val header: FrontMatter?) {
    private fun existing(kind: String, candidates: List<String>): String? {
        val template = folder.template.firstOrNull { it.kind == kind }?.key
        return (listOfNotNull(template) + candidates).firstOrNull { header != null && it in header.keys }
    }

    private val titleKey = existing("title", PostKeys.TITLE)
    private val descriptionKey = existing("description", listOf("description"))
    private val languageKey = existing("language", listOfNotNull(folder.languageKey) + PostKeys.LANGUAGE)
    private val tagKey = existing("tags", PostKeys.TAGS)
    private val language = languageKey?.let { header?.scalar(it) }
    private val tags = tagKey?.let { header?.list(it) }
    private val rule = folder.draft
    private val hidden = header != null && rule != null && rule.hides(header.scalar(rule.key), header.style(rule.key))
    private fun isLanguage(tag: String) = folder.languageAsTag && tag.equals(language, ignoreCase = true)
    private fun visible(tag: String): String? = if (isLanguage(tag)) null else PostRules.tagOf("#$tag")
    private val visibleTags = tags.orEmpty().mapNotNull(::visible).distinct()
    private val hashtagLine = visibleTags.joinToString(" ") { "#$it" }

    fun acceptsTags(body: String) = tags != null && (visibleTags.isEmpty() || suffix(body).isNotEmpty())

    val fields = PostDraft("", folder.path, titleKey?.let { header?.scalar(it) },
        descriptionKey?.let { header?.scalar(it) }, language, hidden)

    /** Only the importer's own complete, matching link paragraph may disappear on an update. */
    fun withoutImporterLine(body: String): String {
        if (visibleTags.isEmpty()) return body
        val last = markdown.parse(body).lastChild as? Paragraph ?: return body
        val span = last.sourceSpans.singleOrNull() ?: return body
        val start = span.inputIndex
        if (span.columnIndex != 0 || start > 0 && !body.substring(0, start - 1).substringAfterLast('\n').isBlank())
            return body
        val expected = visibleTags.joinToString(" ") { "[#$it](/tags/$it)" }
        if (body.substring(start, start + span.length) != expected) return body
        return body.take(start).removeSuffix("\n")
    }

    fun suffix(body: String): String {
        if (hashtagLine.isEmpty()) return ""
        val suffix = PostPhotos.gap(body) + hashtagLine
        // An unclosed fence or HTML block owns the end of the document. Never put
        // generated text there, even if its spelling happens to look like a tag.
        return if (PostRules.splitHashtags(body + suffix).tags == visibleTags) suffix else ""
    }

    /** Do not claim a literal hashtag paragraph in the original body when the generated line is deleted. */
    fun split(body: String, text: String): PostRules.Hashtags {
        if (tags == null) return PostRules.Hashtags(text, emptyList())
        val suffix = suffix(body)
        if (suffix.isEmpty() && visibleTags.isNotEmpty()) return PostRules.Hashtags(text, visibleTags)
        if (text == body + suffix) return PostRules.Hashtags(body, visibleTags)
        if (text == body || text.trimEnd('\n') == body.trimEnd('\n') && suffix.isNotEmpty())
            return PostRules.Hashtags(body, emptyList())
        val document = markdown.parse(text)
        val block = PostRules.tagBlock(text, document)
        if (block.tags.isEmpty()) {
            // A newly opened block can swallow the generated paragraph. Only the exact
            // original line can be separated safely. Leave an ambiguous edit on the phone.
            if (suffix.isNotEmpty() && (document.lastChild is FencedCodeBlock || document.lastChild is HtmlBlock)) {
                val end = text.trimEnd()
                if (end.endsWith("\n\n$hashtagLine"))
                    return PostRules.Hashtags(end.removeSuffix(suffix), visibleTags)
                val line = end.substringAfterLast('\n').trimStart()
                if (PostRules.splitHashtags(line).tags.isNotEmpty()) throw AmbiguousEditTags()
            }
            return PostRules.Hashtags(text, emptyList())
        }
        val last = requireNotNull(block.paragraph)
        val paragraph = text.substring(last.start, last.end)
        val before = text.take(last.start)
        // The source may have ended in an ordinary hashtag paragraph even before we appended
        // the editable one. Keep that paragraph if the user deleted only the appended line.
        if (body.trimEnd('\n').endsWith(paragraph) && !before.trimEnd('\n').endsWith(paragraph)) {
            val original = PostRules.tagBlock(body, markdown.parse(body))
            if (original.tags.isNotEmpty() && original.paragraph?.let { body.substring(it.start, it.end) } == paragraph)
                return PostRules.Hashtags(text, emptyList())
        }
        // Strip only the line breaks we inserted, including when both the tags and prose changed.
        val prose = if (before.trimEnd('\n') == body.trimEnd('\n')) body
            else if (suffix.isEmpty()) text.take(block.bodyEnd)
            else before.removeSuffix(PostPhotos.gap(body))
        return PostRules.Hashtags(prose, block.tags)
    }

    /** A blank original is literal. Only clearing a changed field asks for an automatic value. */
    fun automatic(draft: PostDraft, split: PostRules.Hashtags) = OpenedPost.Automatic(
        title = if (draft.title != fields.title && draft.title.isNullOrBlank())
            PostRules.autoTitle(split.body, folder.titleLimit ?: PostRules.DEFAULT_TITLE_LIMIT) else null,
        description = if (draft.description != fields.description && draft.description.isNullOrBlank())
            PostRules.autoDescription(split.body) else null,
    )

    fun patch(draft: PostDraft, split: PostRules.Hashtags): String {
        if (header == null) {
            require(draft.title == null && draft.description == null && draft.language == null && !draft.draft)
            return ""
        }
        var result: FrontMatter = header
        val generated = automatic(draft, split)
        if (draft.title != fields.title) {
            val limit = folder.titleLimit
            val title = generated.title ?: requireNotNull(draft.title)
            require(fields.title != null && title.isNotBlank() && (limit == null || title.length <= limit))
            result = result.with(requireNotNull(titleKey), title)
        }
        if (draft.description != fields.description) {
            val description = generated.description ?: requireNotNull(draft.description)
            require(fields.description != null && description.isNotBlank())
            result = result.with(requireNotNull(descriptionKey), description)
        }
        if (draft.language != language) {
            require(language != null && draft.language in folder.languages)
            result = result.with(requireNotNull(languageKey), requireNotNull(draft.language))
        }
        if (draft.draft != hidden) {
            require(rule != null)
            if (rule.key in header.keys) {
                require(header.style(rule.key) == "plain" &&
                    (hidden || header.scalar(rule.key).equals(rule.visibleValue, ignoreCase = true)))
            }
            result = result.withBoolean(rule.key, if (draft.draft) rule.hiddenValue else rule.visibleValue)
        }
        if (tags != null && (split.tags != visibleTags || language != draft.language && tags.any(::isLanguage))) {
            val requested = if (language == draft.language && tags.any(::isLanguage))
                split.tags.filterNot(::isLanguage) else split.tags
            val updated = editedTags(tags, requested, draft.language)
            if (updated != tags) result = result.withList(requireNotNull(tagKey), updated)
        }
        return result.text
    }

    /** Keep every spelling of a retained tag, including duplicates. The editor shows each
     * lower-case name once. Unsupported tags and language markers keep their source slots. */
    private fun editedTags(original: List<String>, requested: List<String>, newLanguage: String?): List<String> {
        val wanted = requested.toSet()
        val slots = original.map(::visible)
        val spellings = original.groupBy(::visible)
        val last = slots.indexOfLast { it != null }
        val result = mutableListOf<String>()
        val pending = ArrayDeque(requested)
        val keepOrder = visibleTags.filter { it in wanted } == requested.filter { it in spellings }
        val seen = mutableSetOf<String>()
        fun emit(key: String) {
            result.addAll(spellings[key] ?: listOf(key))
        }
        for ((i, tag) in original.withIndex()) {
            val key = slots[i]
            when {
                key == null -> {
                    if (!isLanguage(tag) || language == newLanguage) result.add(tag)
                    else if (wanted.none { it.equals(newLanguage, true) } && result.none { it.equals(newLanguage, true) })
                        result.add(requireNotNull(newLanguage))
                }
                key !in wanted -> Unit
                keepOrder -> {
                    if (seen.add(key)) {
                        while (pending.first() != key) emit(pending.removeFirst())
                        pending.removeFirst()
                    }
                    result.add(tag)
                }
                seen.add(key) -> emit(pending.removeFirst())
            }
            if (i == last) while (pending.isNotEmpty()) emit(pending.removeFirst())
        }
        if (last == -1) result.addAll(requested)
        return result
    }

    private companion object {
        val markdown = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
    }
}
