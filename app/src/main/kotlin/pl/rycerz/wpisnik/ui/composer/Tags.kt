package pl.rycerz.wpisnik.ui.composer

import org.commonmark.node.Paragraph
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.post.PostRules
import java.text.Normalizer
import java.util.Locale

/** At most this many tags are suggested (Decision 4). */
private const val SUGGESTION_LIMIT = 10

private val blockParser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()

/**
 * Tags used before for the hashtag the [cursor] ends in the text's last paragraph (Decision 4, D.12): at most 10
 * whose NFC lower-case form starts with the typed part, most used first, ties alphabetical, without the tags already
 * in the block, the one typed so far among them. [used] holds one entry per use, as the cached posts list them; an
 * entry that cannot be written as a hashtag is never suggested. Suggestions are in NFC lower case, the form the tag
 * block gives them.
 */
fun suggestTags(text: String, cursor: Int, used: List<String>): List<String> {
    val token = typedHashtag(text, cursor) ?: return emptyList()
    val typed = normal(text.substring(token.hash + 1, cursor))
    val left = blockTags(text, token, cursor) + typed
    val counts = HashMap<String, Int>()
    for (entry in used) {
        val tag = normal(entry)
        if (tag.startsWith(typed) && tag !in left) counts[tag] = (counts[tag] ?: 0) + 1
    }
    return counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .asSequence().map { it.key }.filter(::writable).take(SUGGESTION_LIMIT).toList()
}

/**
 * Replaces the hashtag the [cursor] ends in the last paragraph with `#`[tag] and one space, and returns the new text
 * with the cursor after that space. A space already after the token is kept rather than doubled. Without such a token,
 * or for a tag that is no hashtag, the text and cursor come back unchanged.
 */
fun applyTag(text: String, cursor: Int, tag: String): Pair<String, Int> {
    val hash = typedHashtag(text, cursor)?.hash ?: return text to cursor
    if (!writable(tag)) return text to cursor
    val after = if (cursor < text.length && text[cursor] == ' ') cursor + 1 else cursor
    val written = "#$tag "
    return text.substring(0, hash) + written + text.substring(after) to hash + written.length
}

/** A token being typed: the offset of its `#` and of the line where the last paragraph starts. */
private class Token(val hash: Int, val paragraph: Int)

/**
 * The token the [cursor] ends: a run without whitespace, set apart by whitespace or the text's edges, that would be a
 * hashtag once a letter is typed, and that lies in the last top-level block, which Markdown makes a paragraph.
 * Null otherwise.
 */
private fun typedHashtag(text: String, cursor: Int): Token? {
    if (cursor !in 0..text.length || splitsPair(text, cursor)) return null
    if (cursor < text.length && !isSpace(text.codePointAt(cursor))) return null
    var start = cursor
    while (start > 0) {
        val c = text.codePointBefore(start)
        if (isSpace(c)) break
        start -= Character.charCount(c)
    }
    if (start == cursor || text[start] != '#') return null
    // PostRules decides what a hashtag is: the typed part followed by one letter must be one.
    if (PostRules.splitHashtags(text.substring(start, cursor) + "a").tags.size != 1) return null
    val paragraph = lastParagraphStart(text) ?: return null
    return if (start >= paragraph) Token(start, paragraph) else null
}

/** The offset of the line where the last top-level block starts, when that block is a paragraph. */
private fun lastParagraphStart(text: String): Int? {
    val paragraph = blockParser.parse(text).lastChild as? Paragraph ?: return null
    val line = paragraph.sourceSpans.firstOrNull()?.lineIndex ?: return null
    val starts = lineStarts(text)
    return if (line in 0 until starts.size - 1) starts[line] else null
}

/**
 * The tags of the block that the [token] ending at [cursor] is typed into, the token itself left out, so a block that
 * is not valid only because of the half-typed token still counts. A block that [PostRules.splitHashtags] finds in an
 * earlier paragraph does not.
 */
private fun blockTags(text: String, token: Token, cursor: Int): Set<String> {
    val rest = text.removeRange(token.hash, cursor)
    val split = PostRules.splitHashtags(rest)
    if (split.tags.isEmpty()) return emptySet()
    var start = split.body.length
    while (start < rest.length && rest[start].isWhitespace()) start++
    return if (start >= token.paragraph) split.tags.toSet() else emptySet()
}

/** A tag that `#` and the tag make one hashtag of, as the block would keep it. */
private fun writable(tag: String): Boolean {
    var i = 0
    while (i < tag.length) {
        val c = tag.codePointAt(i)
        if (isSpace(c)) return false
        i += Character.charCount(c)
    }
    return PostRules.splitHashtags("#$tag").tags.size == 1
}

/** Tags compare as PostRules keeps them: NFC, lower case. */
private fun normal(tag: String) = Normalizer.normalize(tag, Normalizer.Form.NFC).lowercase(Locale.ROOT)

/** Whitespace as PostRules splits the block's tokens: `[\s\p{Z}]`. */
private fun isSpace(c: Int): Boolean = c == ' '.code || c in 0x09..0x0D || when (Character.getType(c)) {
    Character.SPACE_SEPARATOR.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> true
    else -> false
}

private fun splitsPair(text: String, at: Int) =
    at in 1 until text.length && text[at - 1].isHighSurrogate() && text[at].isLowSurrogate()
