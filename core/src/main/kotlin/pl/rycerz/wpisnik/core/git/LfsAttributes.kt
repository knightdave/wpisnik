package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.util.QuotedString

internal class InvalidAttributes : Exception("Cannot determine photo storage at this revision")

/** [photos] contains only new photo writes. [tree] and [read] must describe the same tip. */
internal fun lfsPhotos(
    photos: Set<String>,
    tree: Map<String, TreeEntry>,
    read: (TreeEntry, Int) -> ByteArray?,
): Set<String> {
    val rules = TipAttributes(tree, read, photos.size)
    return photos.filterTo(mutableSetOf(), rules::tracked)
}

private const val FILE_LIMIT = 256 * 1024
private val spaces = Regex("[ \t\r]+")
private val attributeName = Regex("[A-Za-z0-9_.][A-Za-z0-9_.-]*")

private class TipAttributes(
    private val tree: Map<String, TreeEntry>,
    private val read: (TreeEntry, Int) -> ByteArray?,
    photos: Int,
) {
    private class Rule(val pattern: AttributePattern, val assignments: List<String>)

    private val directories = mutableMapOf<String, List<Rule>>()
    private val macros = mutableMapOf<String, List<String>>()
    private var remainingBytes = 1024 * 1024
    private var remainingRules = 4096
    // Every photo is matched against every rule.
    private var remainingWork = maxOf(16, 2 * photos) * 1024 * 1024

    private fun spend(work: Int) {
        remainingWork -= work
        if (remainingWork < 0) throw InvalidAttributes()
    }

    fun tracked(path: String): Boolean {
        if (path.length > 4096 || path.count { it == '/' } > 64) throw InvalidAttributes()
        val matches = mutableListOf<List<String>>()
        var start = 0
        while (true) {
            val prefix = path.substring(0, start)
            val rules = directories.getOrPut(prefix) { load(prefix) }
            if (rules.isNotEmpty()) {
                val relative = path.substring(start).gitBytes()
                for (rule in rules) {
                    if (rule.pattern.matches(relative, ::spend)) matches.add(rule.assignments)
                }
            }
            val slash = path.indexOf('/', start)
            if (slash < 0) break
            start = slash + 1
        }
        // Git resolves each name once, from the nearest file and last assignment backwards.
        // Expanding a set macro here also handles overrides of the macro itself and cycles.
        val seen = mutableSetOf<String>()
        val pending = ArrayDeque<String>()
        for (assignments in matches.asReversed()) {
            pending.addAll(assignments)
            while (pending.isNotEmpty()) {
                val token = pending.removeLast()
                val name = nameOf(token)
                if (!seen.add(name)) continue
                if (name == "filter") return token == "filter=lfs"
                if (token == name) macros[name]?.let { pending.addAll(it) }
            }
        }
        return false
    }

    private fun load(prefix: String): List<Rule> {
        val path = prefix + ".gitattributes"
        val file = tree[path] ?: return emptyList()
        if (file.path != path || !file.isFile) throw InvalidAttributes()
        val limit = minOf(FILE_LIMIT, remainingBytes)
        val bytes = read(file, limit) ?: throw InvalidAttributes()
        if (bytes.size > limit || Publishers.blobId(bytes) != file.blobId) throw InvalidAttributes()
        remainingBytes -= bytes.size
        // Attribute files are byte streams, including comments and non-UTF-8 paths.
        // Git stops at the first NUL in a committed attributes blob.
        val text = String(bytes, Charsets.ISO_8859_1).substringBefore('\u0000')
        val rules = mutableListOf<Rule>()
        for (raw in text.removePrefix("\u00ef\u00bb\u00bf").split('\n')) {
            val line = raw.trim(' ', '\t', '\r')
            if (line.isEmpty() || line[0] == '#') continue
            if (line.length > 2048 || --remainingRules < 0) throw InvalidAttributes()
            val end = patternEnd(line)
            val token = line.substring(0, end)
            val pattern = if (token.startsWith('"')) {
                QuotedString.GIT_PATH.dequote(token.toByteArray(Charsets.ISO_8859_1), 0, end).gitBytes()
            } else token
            if (pattern.isEmpty() || pattern[0] == '!') continue
            val tail = line.substring(end).trimStart(' ', '\t', '\r')
            val assignments = if (tail.isEmpty()) emptyList() else tail.split(spaces)
            if (assignments.any { !validName(nameOf(it)) }) continue
            if (pattern.startsWith("[attr]")) {
                val name = pattern.removePrefix("[attr]")
                if (prefix.isEmpty() && validName(name)) macros[name] = assignments
            } else if (assignments.isNotEmpty()) {
                if (pattern.length > 512) throw InvalidAttributes()
                rules.add(Rule(AttributePattern(pattern), assignments))
            }
        }
        return rules
    }
}

// Git's ? consumes one byte. Give the matcher one character per UTF-8 byte on both sides.
private fun String.gitBytes(): String = String(encodeToByteArray(), Charsets.ISO_8859_1)

private fun validName(name: String): Boolean = !name.startsWith("builtin_") && attributeName.matches(name)

private fun nameOf(token: String): String =
    (if (token.startsWith('-') || token.startsWith('!')) token.drop(1) else token).substringBefore('=')

// A C-quoted path may contain spaces before the assignments.
private fun patternEnd(line: String): Int {
    if (line[0] == '"') {
        var i = 1
        while (i < line.length) {
            when (line[i++]) {
                '\\' -> i++
                '"' -> return i
            }
        }
    }
    return line.indexOfAny(charArrayOf(' ', '\t', '\r')).takeIf { it >= 0 } ?: line.length
}
