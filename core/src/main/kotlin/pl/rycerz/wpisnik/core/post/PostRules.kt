package pl.rycerz.wpisnik.core.post

import java.text.Normalizer

object PostRules {
    private val combiningMarks = Regex("\\p{M}+")
    private val separators = Regex("[^a-z0-9]+")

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
}
