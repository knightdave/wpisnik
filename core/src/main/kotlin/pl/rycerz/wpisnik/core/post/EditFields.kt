package pl.rycerz.wpisnik.core.post

import org.commonmark.node.Paragraph
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.PostKeys
import pl.rycerz.wpisnik.core.site.hides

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

    fun suffix(body: String): String = if (hashtagLine.isEmpty()) "" else PostPhotos.gap(body) + hashtagLine

    /** Do not claim a literal hashtag paragraph in the original body when the generated line is deleted. */
    fun split(body: String, text: String): PostRules.Hashtags {
        if (tags == null) return PostRules.Hashtags(text, emptyList())
        val suffix = suffix(body)
        if (text == body + suffix) return PostRules.Hashtags(body, visibleTags)
        if (text == body || text.trimEnd('\n') == body.trimEnd('\n') && suffix.isNotEmpty())
            return PostRules.Hashtags(body, emptyList())
        val block = PostRules.tagBlock(text, markdown.parse(text))
        if (block.tags.isEmpty()) {
            // Inside a code fence the same characters are literal. Keep the header unchanged.
            val keep = suffix.isNotEmpty() && text.endsWith(suffix)
            return PostRules.Hashtags(text, if (keep) visibleTags else emptyList())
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

    fun patch(draft: PostDraft, split: PostRules.Hashtags): String {
        if (header == null) {
            require(draft.title == null && draft.description == null && draft.language == null && !draft.draft)
            return ""
        }
        var result: FrontMatter = header
        if (draft.title != fields.title) {
            val limit = folder.titleLimit
            val title = draft.title?.takeUnless { it.isBlank() } ?: PostRules.autoTitle(split.body,
                limit ?: PostRules.DEFAULT_TITLE_LIMIT)
            require(fields.title != null && title.isNotBlank() && (limit == null || title.length <= limit))
            result = result.with(requireNotNull(titleKey), title)
        }
        if (draft.description != fields.description) {
            val description = draft.description?.takeUnless { it.isBlank() } ?: PostRules.autoDescription(split.body)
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
            val keep = if (split.tags == visibleTags) {
                tags.map { if (isLanguage(it)) requireNotNull(draft.language) else it }
            } else {
                val newTags = split.tags + tags.filter { visible(it) == null && !isLanguage(it) }
                if (folder.languageAsTag && draft.language != null && newTags.none { it.equals(draft.language, true) })
                    newTags + draft.language else newTags
            }
            result = result.withList(requireNotNull(tagKey), keep)
        }
        return result.text
    }

    private companion object {
        val markdown = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
    }
}
