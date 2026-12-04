package pl.rycerz.wpisnik.core.site

object SiteDetect {
    fun detect(paths: Set<String>, presets: List<Preset> = Presets.all): Preset =
        presets.firstOrNull { preset ->
            preset.detect.any { rule ->
                rule.all.all { matches(it, paths) } && rule.none.none { matches(it, paths) }
            }
        } ?: presets.first { it.detect.isEmpty() }

    private fun matches(marker: String, paths: Set<String>): Boolean = when {
        marker.endsWith('/') -> paths.any { it.startsWith(marker) }
        '/' in marker -> false
        '*' in marker -> {
            val glob = filenameGlob(marker)
            paths.any { '/' !in it && glob.matches(it) }
        }
        else -> marker in paths
    }
}

// Git tree entries are decoded names, independent of the host filesystem's path encoding.
private fun filenameGlob(marker: String): Regex {
    val pattern = StringBuilder()
    var i = 0
    var inGroup = false
    fun literal(c: Char) {
        if (c in """\.^$|?*+()[]{}""") pattern.append('\\')
        pattern.append(c)
    }
    while (i < marker.length) {
        when (val c = marker[i++]) {
            '*' -> {
                while (i < marker.length && marker[i] == '*') i++
                pattern.append(".*")
            }
            '?' -> pattern.append('.')
            '\\' -> {
                require(i < marker.length) { "Trailing escape in filename glob: $marker" }
                literal(marker[i++])
            }
            '[' -> {
                pattern.append('[')
                if (marker.getOrNull(i) == '!') {
                    pattern.append('^')
                    i++
                }
                val end = marker.indexOf(']', i)
                require(end > i) { "Invalid character class in filename glob: $marker" }
                while (i < end) {
                    val member = marker[i++]
                    if (member in """\[^&""") pattern.append('\\')
                    pattern.append(member)
                }
                pattern.append(']')
                i++
            }
            '{' -> {
                require(!inGroup) { "Nested alternatives in filename glob: $marker" }
                inGroup = true
                pattern.append("(?:")
            }
            '}' -> {
                if (inGroup) pattern.append(')') else literal(c)
                inGroup = false
            }
            ',' -> if (inGroup) pattern.append('|') else literal(c)
            else -> literal(c)
        }
    }
    require(!inGroup) { "Unclosed alternatives in filename glob: $marker" }
    return Regex(pattern.toString(), RegexOption.DOT_MATCHES_ALL)
}
