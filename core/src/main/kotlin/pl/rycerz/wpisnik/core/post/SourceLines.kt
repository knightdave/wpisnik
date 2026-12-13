package pl.rycerz.wpisnik.core.post

import org.eclipse.jgit.diff.HistogramDiff
import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.diff.RawTextComparator

/** The editor sees LF. Preserve each line's separator even across disjoint edits to a mixed file. */
internal class SourceLines(private val source: String, preferred: String) {
    val text = source.replace("\r\n", "\n").replace('\r', '\n')
    private val endings = Regex("\r\n|\r|\n").findAll(source).map { it.value }.toList()
    private val usual = endings.firstOrNull() ?: preferred

    fun restore(edited: String): String {
        if (edited == text) return source
        if (endings.all { it == usual }) return edited.replace("\n", usual)
        val before = RawText(text.encodeToByteArray())
        val after = RawText(edited.encodeToByteArray())
        // Avoid a quadratic fallback on posts containing thousands of identical lines.
        val changes = HistogramDiff().apply { setFallbackAlgorithm(null) }.diff(RawTextComparator.DEFAULT, before, after)
        val result = StringBuilder()
        var line = 0
        var start = 0
        var offset = 0
        var next = 0
        for (i in edited.indices) {
            if (edited[i] != '\n') continue
            while (next < changes.size && changes[next].endB <= line) {
                val change = changes[next++]
                offset = change.endA - change.endB
            }
            val change = changes.getOrNull(next)
            val index = if (change == null || line < change.beginB) line + offset else
                (change.beginA + line - change.beginB).coerceAtMost(change.endA - 1)
            result.append(edited, start, i).append(endings.getOrNull(index) ?: usual)
            start = i + 1
            line++
        }
        return result.append(edited, start, edited.length).toString()
    }
}
