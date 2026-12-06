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

    private const val ELLIPSIS = "..."
    private const val MAX_TAG_LENGTH = 64
    private val markdown = Parser.builder().build()
    private val markdownWithLines = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
    private val whitespace = Regex("[\\s\\p{Z}]+")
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
        val unchanged = Hashtags(body, emptyList())
        // The tag block is the document's last top-level block, and Markdown decides that it is a paragraph.
        val paragraph = markdownWithLines.parse(body).lastChild as? Paragraph ?: return unchanged
        val lines = lines(body)
        val first = paragraph.sourceSpans.firstOrNull()?.lineIndex ?: return unchanged
        val last = paragraph.sourceSpans.last().lineIndex
        if (first < 0 || last > lines.lastIndex) return unchanged
        if (first > 0 && !lines[first - 1].blank) return unchanged   // a paragraph right under a heading is not set apart
        val tokens = (first..last).flatMap { line -> lines[line].text.split(whitespace).filter { it.isNotEmpty() } }
        if (tokens.isEmpty() || !tokens.all { it.length <= MAX_TAG_LENGTH + 1 && hashtag.matches(it) }) return unchanged
        val tags = tokens.map { Normalizer.normalize(it.substring(1), Normalizer.Form.NFC).lowercase(Locale.ROOT) }.distinct()
        var kept = first - 1
        while (kept >= 0 && lines[kept].blank) kept--
        return Hashtags(if (kept < 0) "" else body.substring(0, lines[kept].next), tags)
    }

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

    private class Line(val text: String, val next: Int) {
        /** Blank as Markdown defines it: nothing but spaces and tabs. A line of other whitespace is content. */
        val blank: Boolean get() = text.all { it == ' ' || it == '\t' }
    }

    /** Lines without their terminators (\r\n, \n or \r); [Line.next] is the offset after the terminator. */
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
            add(Line(text.substring(start, end), next))
            start = next
        }
    }
}
