package pl.rycerz.wpisnik.core.post

import org.commonmark.node.HardLineBreak
import org.commonmark.node.Image
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/** One image on a line of its own: [start] until [end] of the text, the address and the unescaped description. */
data class PictureLine(val start: Int, val end: Int, val url: String, val description: String)

/** A paragraph of nothing but such lines. The site shows several of them as a grid. */
data class PictureGroup(val lines: List<PictureLine>) {
    val start: Int get() = lines.first().start
    val end: Int get() = lines.last().end
}

sealed interface PictureSpot {
    /** Splits a paragraph the cursor stands in. */
    data class Cursor(val offset: Int) : PictureSpot
    /** One of [PostPictures.gaps]. */
    data class Gap(val offset: Int) : PictureSpot
    /** In the grid of the picture whose line starts at [line]. */
    data class Beside(val line: Int, val after: Boolean) : PictureSpot
}

/** Every change keeps the text plain Markdown and the closing hashtags last. */
object PostPictures {
    /** The [cursor] stands below the picture's group, where writing goes on. An added or moved [line] starts there. */
    data class Change(val text: String, val cursor: Int, val line: Int? = null)

    private val parser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build()

    fun groups(text: String): List<PictureGroup> = groups(text, parser.parse(text))

    /** [document] is a parse of [text] with source spans of blocks at least. */
    fun groups(text: String, document: Node): List<PictureGroup> =
        document.children().mapNotNull { (it as? Paragraph)?.let { paragraph -> group(paragraph, text) } }.toList()

    /** The start of every top-level block up to the closing hashtags, or the end of a text without them. */
    fun gaps(text: String, document: Node): List<Int> {
        val outline = Outline(text, document)
        return outline.blocks.map { it.start } + outline.end
    }

    /** Null when the lines would not render as pictures there, as in a code block that never closes. */
    fun insert(text: String, spot: PictureSpot, lines: List<String>): Change? {
        val added = lines.joinToString("\n")
        val urls = groups(added).singleOrNull()?.lines?.map { it.url } ?: return null
        if (urls.size != lines.size) return null
        val before = PostRules.splitHashtags(text)
        val at: Int
        val size: Int
        val result: String
        if (spot is PictureSpot.Beside) {
            val group = groups(text).firstOrNull { g -> g.lines.any { it.start == spot.line } } ?: return null
            val line = group.lines.first { it.start == spot.line }
            at = if (spot.after) line.end + 1 else line.start
            size = group.lines.size + urls.size
            result = if (spot.after) text.take(line.end) + "\n" + added + text.drop(line.end)
                else text.take(line.start) + added + "\n" + text.drop(line.start)
        } else {
            val offset = when (spot) {
                // The last paragraph of hashtags belongs to the front matter, even if the cursor is there.
                is PictureSpot.Cursor -> spot.offset.coerceAtMost(before.body.length)
                is PictureSpot.Gap -> spot.offset.takeIf { it in gaps(text, parser.parse(text)) } ?: return null
                is PictureSpot.Beside -> return null
            }
            if (offset !in 0..text.length) return null
            // An opened post begins with the line break below its front matter. Keep it there.
            val split = offset.coerceAtLeast(text.length - text.trimStart('\n').length)
            val left = text.take(split)
            val right = text.drop(split)
            if (left.lastOrNull()?.isHighSurrogate() == true) return null
            val prefix = if (left.isBlank()) left else left + PostPhotos.gap(left)
            at = prefix.length
            size = urls.size
            // Leave an empty paragraph to go on writing below a picture that ends the text.
            result = prefix + added + if (right.isBlank()) "\n\n" else PostPhotos.gap(right, before = true) + right
        }
        val group = groups(result).firstOrNull { at in it.start until it.end } ?: return null
        val placed = group.lines.filter { it.start in at until at + added.length }.map { it.url }
        if (group.lines.size != size || placed != urls || PostRules.splitHashtags(result).tags != before.tags ||
            PostPhotos.images(result).sorted() != (PostPhotos.images(text) + urls).sorted()) return null
        return Change(result, below(result, group.end), at)
    }

    fun remove(text: String, line: PictureLine): Change {
        val group = groupOf(text, line)
        val i = group.lines.indexOf(line)
        if (group.lines.size > 1) {
            val result = if (i < group.lines.lastIndex) text.removeRange(line.start, group.lines[i + 1].start)
                else text.removeRange(group.lines[i - 1].end, line.end)
            return Change(result, below(result, group.end - (text.length - result.length)))
        }
        val before = text.take(group.start)
        val left = if (before.isBlank()) before else before.trimEnd('\n')
        val right = text.drop(group.end).trimStart('\n')
        if (left.isBlank() || right.isEmpty()) return Change(left + right, left.length)
        return Change(left + "\n\n" + right, left.length + 2)
    }

    /** The same text when the picture already stands at [spot]. */
    fun move(text: String, line: PictureLine, spot: PictureSpot): Change? {
        val group = groupOf(text, line)
        val item = text.substring(line.start, line.end)
        val outline = Outline(text, parser.parse(text))
        val target = when (spot) {
            is PictureSpot.Cursor -> spot.offset
            is PictureSpot.Gap -> spot.offset
            is PictureSpot.Beside -> spot.line
        }
        val own = when (spot) {
            is PictureSpot.Beside -> target == line.start
            else -> group.lines.size == 1 && target in group.start..outline.after(group.start)
        }
        if (own) return Change(text, below(text, group.end), line.start)
        if (target <= line.start) return insert(remove(text, line).text, spot, listOf(item))
        // Nothing before the new place has moved yet, so the old line is still where it was.
        val both = insert(text, spot, listOf(item)) ?: return null
        val old = groups(both.text).flatMap { it.lines }.firstOrNull { it.start == line.start } ?: return null
        val result = remove(both.text, old).text
        val shift = both.text.length - result.length
        return Change(result, both.cursor - shift, both.line?.minus(shift))
    }

    fun describe(text: String, line: PictureLine, description: String): Change {
        val group = groupOf(text, line)
        if (description == line.description) return Change(text, below(text, group.end))
        val result = text.replaceRange(line.start, line.end, PostPhotos.image(description, line.url))
        return Change(result, below(result, group.end + result.length - text.length))
    }

    /**
     * The next place [down] or up: past the neighbour in its grid, out of the grid, then past a paragraph or into the
     * near end of another grid. Both ways pass the same places. Null at the first and the last one. Only a group of
     * [known] addresses is a grid to join.
     */
    fun step(text: String, line: PictureLine, down: Boolean, known: (String) -> Boolean = { true }): PictureSpot? {
        val group = groupOf(text, line)
        val outline = Outline(text, parser.parse(text))
        val neighbour = group.lines.getOrNull(group.lines.indexOf(line) + if (down) 1 else -1)
        if (neighbour != null) return PictureSpot.Beside(neighbour.start, after = down)
        if (group.lines.size > 1) return PictureSpot.Gap(if (down) outline.after(group.start) else group.start)
        val next = outline.blocks.getOrNull(outline.blocks.indexOfFirst { it.start == group.start } + if (down) 1 else -1)
            ?: return null
        val grid = next.group?.takeIf { group -> group.lines.all { known(it.url) } }
        return when {
            grid != null -> PictureSpot.Beside((if (down) grid.lines.first() else grid.lines.last()).start, after = !down)
            down -> PictureSpot.Gap(outline.after(next.start))
            else -> PictureSpot.Gap(next.start)
        }
    }

    /** Null when the paragraph holds anything but plain image lines from its first column on. */
    internal fun group(paragraph: Paragraph, text: String): PictureGroup? {
        val spans = paragraph.sourceSpans
        if (spans.isEmpty()) return null
        val lines = ArrayList<PictureLine>(spans.size)
        var node = paragraph.firstChild
        for ((i, span) in spans.withIndex()) {
            if (i > 0) {
                if (node !is SoftLineBreak && node !is HardLineBreak) return null
                node = node.next
            }
            val image = node as? Image ?: return null
            val url = image.destination
            val line = text.substring(span.inputIndex, span.inputIndex + span.length)
            if (span.columnIndex != 0 || !line.startsWith("![") || !line.endsWith("]($url)") || image.title != null)
                return null
            val alt = image.firstChild
            if (alt != null && (alt !is Text || alt.next != null)) return null
            lines.add(PictureLine(span.inputIndex, span.inputIndex + span.length, url, alt?.literal.orEmpty()))
            node = node.next
        }
        return if (node == null) PictureGroup(lines) else null
    }

    private class Block(val start: Int, val group: PictureGroup?)

    /** The top-level blocks above the closing hashtags. */
    private class Outline(text: String, document: Node) {
        val end: Int
        val blocks: List<Block>

        init {
            val tags = PostRules.tagBlock(text, document)
            end = tags.paragraph?.start?.takeIf { tags.tags.isNotEmpty() } ?: text.length
            blocks = document.children().mapNotNull { node ->
                val span = node.sourceSpans.firstOrNull() ?: return@mapNotNull null
                Block(span.inputIndex - span.columnIndex, (node as? Paragraph)?.let { group(it, text) })
            }.filter { it.start < end }.toList()
        }

        fun after(start: Int): Int = blocks.firstOrNull { it.start > start }?.start ?: end
    }

    private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

    private fun groupOf(text: String, line: PictureLine): PictureGroup =
        requireNotNull(groups(text).firstOrNull { line in it.lines }) { "Not a picture of this text" }

    private fun below(text: String, end: Int): Int {
        var at = end
        while (at < text.length && at < end + 2 && text[at] == '\n') at++
        return at
    }
}
