package pl.rycerz.wpisnik.core.git

private val wildcards = charArrayOf('*', '?', '[', ']', '\\')

/**
 * Git wildcards consume bytes. Reachable offsets after each pattern token take one row of
 * storage. Each star visits each offset once, regardless of earlier ways to reach it.
 */
internal class AttributePattern(pattern: String) {
    private val basename = '/' !in pattern
    private val glob = pattern.removePrefix("/")
    private val plain = glob.indexOfAny(wildcards).let { if (it < 0) glob.length else it }
    // What every match ends with. A / right after the last wildcard is left out: **/ can stand for no folder at all.
    private val ending = glob.substring(glob.lastIndexOfAny(wildcards) + 1).removePrefix("/")

    fun matches(relative: String, spend: (Int) -> Unit): Boolean {
        val path = if (basename) relative.substringAfterLast('/') else relative
        // Most rules name one file or folder, and differ from the path before the first wildcard or after the last.
        spend(plain + ending.length + 1)
        if (!path.regionMatches(0, glob, 0, plain)) return false
        if (plain == glob.length) return path.length == plain
        if (!path.endsWith(ending)) return false
        spend((path.length - plain + 1) * (glob.length - plain + 1))
        val reached = BooleanArray(path.length + 1)
        reached[plain] = true
        var i = plain
        while (i < glob.length) {
            var c = glob[i++]
            if (c == '*') {
                val start = i - 1
                while (glob.getOrNull(i) == '*') i++
                val recursive = i - start >= 2 && (start == 0 || glob[start - 1] == '/') &&
                    (i == glob.length || glob[i] == '/' || glob.startsWith("\\/", i))
                if (recursive && glob.getOrNull(i) == '/') {
                    // **/ consumes zero or more whole directories.
                    i++
                    val first = reached.indexOf(true)
                    if (first < 0) return false
                    for (j in first until path.length) if (path[j] == '/') reached[j + 1] = true
                } else {
                    for (j in path.indices) if (reached[j] && (recursive || path[j] != '/')) reached[j + 1] = true
                }
                continue
            }
            val any = c == '?'
            val group = if (c == '[') groupAt(i) ?: return false else null
            if (group != null) i = group.end
            if (c == '\\') c = glob.getOrNull(i++) ?: return false
            for (j in path.indices.reversed()) {
                val byte = path[j]
                reached[j + 1] = reached[j] && when {
                    any -> byte != '/'
                    group != null -> byte != '/' && group.members[byte.code]
                    else -> byte == c
                }
            }
            reached[0] = false
            if (reached.none { it }) return false
        }
        return reached.last()
    }

    private class Group(val members: BooleanArray, val end: Int)

    private fun groupAt(start: Int): Group? {
        var i = start
        val invert = glob.getOrNull(i) == '!' || glob.getOrNull(i) == '^'
        if (invert) i++
        val first = i
        val members = BooleanArray(256) { invert }
        fun literal(): Char? {
            if (glob.getOrNull(i) == '\\') i++
            return glob.getOrNull(i++)
        }
        while (i < glob.length) {
            if (glob[i] == ']' && i > first) return Group(members, i + 1)
            val end = if (glob.startsWith("[:", i)) glob.indexOf(']', i + 2) else -1
            if (end > i + 2 && glob[end - 1] == ':') {
                val name = glob.substring(i + 2, end - 1)
                for (b in 0..127) {
                    val c = b.toChar()
                    val matches = when (name) {
                        "alnum" -> c.isLetterOrDigit()
                        "alpha" -> c.isLetter()
                        "blank" -> c == ' ' || c == '\t'
                        "cntrl" -> c.isISOControl()
                        "digit" -> c.isDigit()
                        "graph" -> b in 33..126
                        "lower" -> c.isLowerCase()
                        "print" -> b in 32..126
                        "punct" -> b in 33..126 && !c.isLetterOrDigit()
                        "space" -> b in 9..13 || b == 32
                        "upper" -> c.isUpperCase()
                        "xdigit" -> c.digitToIntOrNull(16) != null
                        else -> return null
                    }
                    if (matches) members[b] = !invert
                }
                i = end + 1
            } else {
                val from = literal() ?: return null
                members[from.code] = !invert
                if (glob.getOrNull(i) == '-' && glob.getOrNull(i + 1) != ']') {
                    i++
                    val to = literal() ?: return null
                    for (b in from.code..to.code) members[b] = !invert
                }
            }
        }
        return null
    }
}
