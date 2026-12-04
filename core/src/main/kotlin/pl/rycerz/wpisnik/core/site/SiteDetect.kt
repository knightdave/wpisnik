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
            val glob = Regex(marker.split('*').joinToString(".*", transform = Regex::escape), RegexOption.DOT_MATCHES_ALL)
            paths.any { '/' !in it && glob.matches(it) }
        }
        else -> marker in paths
    }
}
