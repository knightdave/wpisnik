package pl.rycerz.wpisnik.ui.composer

import pl.rycerz.wpisnik.core.post.PostRules
import java.text.Normalizer
import java.util.Locale

/** At most this many tags are suggested (Decision 4). */
private const val SUGGESTION_LIMIT = 10

/**
 * Tags used before for the hashtag the [cursor] ends in the text's last paragraph (Decision 4, D.12): at most 10
 * whose key starts with the typed part's key, most used first, ties alphabetical. Tags the hashtag block
 * already has as another token are left out; a paragraph that is a block but for the token being typed counts as one.
 * In prose outside a block nothing is left out, so a tag typed in full is offered to complete it. [used] holds one
 * entry per use, as the cached posts list them; an entry that cannot be written as a hashtag is never suggested.
 * Suggestions are given as their key. The text's one shared parse is reused. The key is lower case, then NFC: a
 * lower-cased letter can compose anew (J and a combining caron give U+01F0), so the order makes the key idempotent.
 */
fun suggestTags(text: String, cursor: Int, used: List<String>): List<String> {
    val typed = typedHashtag(text, cursor) ?: return emptyList()
    val prefix = key(text.substring(typed.token.start + 1, typed.token.end))
    val others = typed.paragraph.tokens.filter { it != typed.token }
    val inBlock = typed.paragraph.setApart && others.all { it.tag != null }
    val left = if (inBlock) others.mapNotNullTo(HashSet()) { token -> token.tag?.let(::key) } else emptySet()
    val counts = HashMap<String, Int>()
    for (entry in used) {
        val tag = key(entry)
        if (tag.startsWith(prefix) && tag !in left) counts[tag] = (counts[tag] ?: 0) + 1
    }
    return counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .asSequence().map { it.key }.filter(::writable).take(SUGGESTION_LIMIT).toList()
}

/**
 * Replaces the hashtag the [cursor] ends in the last paragraph with `#`[tag] and one space, and returns the new text
 * with the cursor after that space. A space already after the token is kept rather than doubled. Without such a token,
 * or for a tag that is no hashtag, the text and cursor come back unchanged.
 */
fun applyTag(text: String, cursor: Int, tag: String): Pair<String, Int> {
    val hash = typedHashtag(text, cursor)?.token?.start ?: return text to cursor
    if (!writable(tag)) return text to cursor
    val after = if (cursor < text.length && text[cursor] == ' ') cursor + 1 else cursor
    val written = "#$tag "
    return text.substring(0, hash) + written + text.substring(after) to hash + written.length
}

/** Whether the [cursor] ends a hashtag being typed in the last paragraph: the only time suggestions are looked for. */
internal fun endsTypedHashtag(text: String, cursor: Int): Boolean = typedHashtag(text, cursor) != null

/** The token being typed and the last paragraph it is in. */
private class Typed(val token: PostRules.Token, val paragraph: PostRules.LastParagraph)

/**
 * The token of the last top-level paragraph, as the text's analysis splits it, that ends at the [cursor] and starts
 * with `#`: a hashtag, or one once a letter follows (`#`, `#2`). Null otherwise.
 */
private fun typedHashtag(text: String, cursor: Int): Typed? {
    if (cursor !in 0..text.length) return null
    val paragraph = analysis(text).tags.paragraph ?: return null
    val found = paragraph.tokens.binarySearch { it.end.compareTo(cursor) }
    if (found < 0) return null
    val token = paragraph.tokens[found]
    if (text[token.start] != '#') return null
    if (token.tag == null && PostRules.tagOf(text.substring(token.start, token.end) + "a") == null) return null
    return Typed(token, paragraph)
}

/** A tag that `#` makes one hashtag of, by the publication rule. */
private fun writable(tag: String): Boolean = PostRules.tagOf("#$tag") != null

/** The one key tags compare by: lower case, then NFC. */
private fun key(tag: String) = Normalizer.normalize(tag.lowercase(Locale.ROOT), Normalizer.Form.NFC)
