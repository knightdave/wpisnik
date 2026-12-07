package pl.rycerz.wpisnik.core.post

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

object PostRules {
    const val DEFAULT_TITLE_LIMIT = 60
    const val DESCRIPTION_LIMIT = 160

    data class Hashtags(val body: String, val tags: List<String>)

    /** One whitespace-separated token of a line, as UTF-16 offsets [start] until [end]; [tag] is set for a hashtag. */
    data class Token(val start: Int, val end: Int, val tag: String?)

    /**
     * The last top-level block of a text when Markdown makes it a paragraph: the units from the start of its first line
     * to the end of its last, whether the text's start or a blank line sets it apart, and its tokens in order.
     */
    data class LastParagraph(val start: Int, val end: Int, val setApart: Boolean, val tokens: List<Token>)

    /**
     * What one parse says about a text's hashtag block. [tags] and [bodyEnd] are what [splitHashtags] answers: the
     * block's tags, and the length of the body kept before it; without a block, no tags and the text's length.
     */
    data class TagBlock(val paragraph: LastParagraph?, val bodyEnd: Int, val tags: List<String>)

    private const val ELLIPSIS = "..."
    private const val MAX_TAG_LENGTH = 64
    private val markdown = Parser.builder().build()
    private val markdownWithLines = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
    private val whitespace = Regex("[\\s\\p{Z}]+")
    private val token = Regex("[^\\s\\p{Z}]+")
    private val sentenceEnd = Regex("(?<![.!?\u2026])[.!?\u2026]++(?= |\\z)")
    // Same language as #[\p{L}\p{M}\p{Nd}_]*\p{L}[\p{L}\p{M}\p{Nd}_]*, written so that matching stays linear.
    private val hashtag = Regex("#[\\p{M}\\p{Nd}_]*+\\p{L}[\\p{L}\\p{M}\\p{Nd}_]*+")
    private val combiningMarks = Regex("\\p{M}+")
    private val separators = Regex("[^a-z0-9]+")

    fun autoTitle(body: String, limit: Int): String {
        require(limit >= 4) { "title limit must be at least 4, got $limit" }
        val block = firstProseBlock(body) ?: return ""
        val end = sentenceEnd.find(block)?.range?.last?.plus(1) ?: block.length
        var sentence = block.substring(0, end)
        if (sentence.endsWith('.') && !sentence.endsWith("..")) sentence = sentence.dropLast(1)
        return if (sentence.length <= limit) sentence else cut(sentence, limit - ELLIPSIS.length)
    }

    fun autoDescription(body: String): String {
        val text = collapse(proseBlocks(body).joinToString(" "))
        return if (text.length <= DESCRIPTION_LIMIT) text else cut(text, DESCRIPTION_LIMIT)
    }

    fun splitHashtags(body: String): Hashtags {
        val block = tagBlock(body, markdownWithLines.parse(body))
        return if (block.tags.isEmpty()) Hashtags(body, emptyList())
        else Hashtags(body.substring(0, block.bodyEnd), block.tags)
    }

    /**
     * The hashtag block of [body] from [document], its parse by a parser with this file's options and source spans of
     * at least [IncludeSourceSpans.BLOCKS], so a caller that parses anyway need not parse again. [splitHashtags] is
     * built on it and keeps the rule in one place: the block is the last top-level block, a paragraph set apart by a
     * blank line or the text's start, whose every token is a hashtag.
     */
    fun tagBlock(body: String, document: Node): TagBlock {
        val none = TagBlock(null, body.length, emptyList())
        val paragraph = document.lastChild as? Paragraph ?: return none
        val lines = lines(body)
        val first = paragraph.sourceSpans.firstOrNull()?.lineIndex ?: return none
        val last = paragraph.sourceSpans.last().lineIndex
        if (first < 0 || first > last || last > lines.lastIndex) return none
        val setApart = first == 0 || lines[first - 1].blank   // a paragraph right under a heading is not set apart
        val tokens = (first..last).flatMap { index ->
            val line = lines[index]
            token.findAll(line.text).map {
                Token(line.start + it.range.first, line.start + it.range.last + 1, tagOf(it.value))
            }
        }
        val found = LastParagraph(lines[first].start, lines[last].start + lines[last].text.length, setApart, tokens)
        if (!setApart || tokens.isEmpty() || tokens.any { it.tag == null }) {
            return TagBlock(found, body.length, emptyList())
        }
        var kept = first - 1
        while (kept >= 0 && lines[kept].blank) kept--
        return TagBlock(found, if (kept < 0) 0 else lines[kept].next, tokens.mapNotNull { it.tag }.distinct())
    }

    /** The tag a token publishes when it is a hashtag: its [tagKey] without the `#`. Null for any other token. */
    fun tagOf(token: String): String? {
        if (token.length > MAX_TAG_LENGTH + 1 || !hashtag.matches(token)) return null
        return tagKey(token.substring(1))
    }

    /**
     * The one key tags are published and compared by: NFC, lower case, then NFC again. A result of the first two steps
     * that was already NFC comes out byte for byte the same; a lower-cased letter that can compose anew (J and a
     * combining caron give U+01F0) is composed, so the key is idempotent. A tag whose lower-case form was not NFC is
     * now published composed; posts already on the site are not rewritten.
     */
    fun tagKey(tag: String): String =
        Normalizer.normalize(Normalizer.normalize(tag, Normalizer.Form.NFC).lowercase(Locale.ROOT), Normalizer.Form.NFC)

    fun slug(title: String, max: Int = 60): String {
        val lower = combiningMarks.replace(Normalizer.normalize(title, Normalizer.Form.NFD), "").lowercase()
        val ascii = buildString {
            for (c in lower) when (c) {
                'ł' -> append('l')
                'ß' -> append("ss")
                'æ' -> append("ae")
                'ø' -> append('o')
                'đ' -> append('d')
                else -> append(c)
            }
        }
        val words = separators.replace(ascii, "-").trim('-')
        val limit = max.coerceAtLeast(0)
        val shortened = if (words.length <= limit) words else {
            val boundary = words.lastIndexOf('-', limit)
            words.take(if (boundary < 0) limit else boundary)
        }
        return shortened.ifEmpty { "post" }
    }

    private fun collapse(text: String): String = whitespace.replace(text, " ").trim(' ')

    /** Longest prefix of at most [target] UTF-16 units ending on a grapheme boundary, without trailing whitespace, plus "...". */
    private fun cut(text: String, target: Int): String {
        val characters = BreakIterator.getCharacterInstance(Locale.ROOT)
        characters.setText(text)
        var end = if (characters.isBoundary(target)) target else characters.preceding(target)
        while (true) {
            var trimmed = end
            while (trimmed > 0 && text[trimmed - 1] == ' ') trimmed--
            if (trimmed == end || characters.isBoundary(trimmed)) {
                end = trimmed
                break
            }
            end = characters.preceding(trimmed)   // the space was part of a cluster: the whole cluster goes
        }
        return text.substring(0, end) + ELLIPSIS
    }

    /** The first Paragraph or Heading with text, collapsed; later blocks are not rendered. */
    private fun firstProseBlock(body: String): String? {
        var found: String? = null
        walk(markdown.parse(body)) { node ->
            when {
                found != null -> false
                node is Paragraph || node is Heading -> {
                    found = collapse(plainText(node)).ifEmpty { null }
                    false
                }
                node is FencedCodeBlock || node is IndentedCodeBlock || node is HtmlBlock || node is ThematicBreak -> false
                else -> true
            }
        }
        return found
    }

    /** Plain text of every Paragraph and Heading in document order, block quotes and list items included. */
    private fun proseBlocks(body: String): List<String> = buildList {
        walk(markdown.parse(body)) { node ->
            when (node) {
                is Paragraph, is Heading -> {
                    add(plainText(node))
                    false
                }
                is FencedCodeBlock, is IndentedCodeBlock, is HtmlBlock, is ThematicBreak -> false
                else -> true
            }
        }
    }

    private fun plainText(block: Node): String = buildString {
        walk(block) { node ->
            when (node) {
                is Text -> append(node.literal)
                is Code -> append(node.literal)
                is SoftLineBreak, is HardLineBreak -> append(' ')
                is Image, is HtmlInline -> Unit
                else -> return@walk true
            }
            false
        }
    }

    /** Pre-order walk below [root] without recursion; [enter] returns whether to visit a node's children. */
    private inline fun walk(root: Node, enter: (Node) -> Boolean) {
        var node: Node = root.firstChild ?: return
        while (true) {
            val child = if (enter(node)) node.firstChild else null
            if (child != null) {
                node = child
                continue
            }
            var up: Node = node
            while (up.next == null) {
                up = up.parent ?: return
                if (up === root) return
            }
            node = up.next
        }
    }

    private class Line(val start: Int, val text: String, val next: Int) {
        /** Blank as Markdown defines it: nothing but spaces and tabs. A line of other whitespace is content. */
        val blank: Boolean get() = text.all { it == ' ' || it == '\t' }
    }

    /** Lines without their terminators (\r\n, \n or \r), from [Line.start]; [Line.next] is the offset after the terminator. */
    private fun lines(text: String): List<Line> = buildList {
        var start = 0
        while (start < text.length) {
            var end = start
            while (end < text.length && text[end] != '\n' && text[end] != '\r') end++
            val next = when {
                end >= text.length -> end
                text[end] == '\r' && end + 1 < text.length && text[end + 1] == '\n' -> end + 2
                else -> end + 1
            }
            add(Line(start, text.substring(start, end), next))
            start = next
        }
    }
}
