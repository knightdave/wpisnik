package pl.rycerz.wpisnik.core.post

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

internal fun independentYaml(frontMatterText: String): Map<String, Any?> {
    val lines = frontMatterText.removePrefix("\uFEFF").lines().dropLastWhile { it.isEmpty() }
    require(lines.size >= 2 && lines.first() == "---" && lines.last() == "---")
    val block = lines.subList(1, lines.lastIndex).joinToString("\n", postfix = "\n")
    val result = Load(LoadSettings.builder().build()).loadFromString(block) as Map<*, *>
    return result.entries.associate { (key, value) -> (key as String) to value }
}
