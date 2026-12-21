package pl.rycerz.wpisnik.outbox

import java.net.URLDecoder
import java.nio.charset.CharacterCodingException
import java.text.Normalizer
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.TreeEntry

private val binaryMedia = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "apng")
private const val MAX_FILE = 1 shl 20
private const val MAX_SCAN = 8 shl 20
private const val MAX_COMPARISONS = 64L shl 20
private val bundleIndex = Regex("""_?index(?:\.[^.]+)?\.(?:md|mdx|markdown|html|rst|org|adoc)""", RegexOption.IGNORE_CASE)
private fun String.isPhoto() = substringAfterLast('.', "").lowercase() in binaryMedia

/**
 * Candidates come only from the opened source. Compare their original identities with the current
 * tree, then inspect the proposed final text, including unlisted files and the new post headers.
 * A missing, unsupported or oversized input leaves photos in place. Never fetch the site to clean up.
 */
internal fun unreferencedPhotos(
    tree: Map<String, TreeEntry>,
    candidates: Set<TreeEntry>,
    writes: Map<String, ByteArray>,
    deletes: Set<String>,
    protected: Set<String>,
    postFolders: List<String> = emptyList(),
    read: (TreeEntry, Int) -> ByteArray?,
): Set<String> {
    val possible = candidates.filterTo(linkedSetOf()) {
        it.mode == 0x81a4 && tree[it.path] == it && it.path.isPhoto() &&
            it.path !in writes && it.path !in deletes && it.path !in protected
    }
    if (possible.isEmpty()) return emptySet()
    val paths = (tree.keys - deletes) + writes.keys
    // A surviving page bundle can select its cover or gallery by convention, even with no
    // literal image name in the repository. Look at the resulting pages, including new ones.
    val bundles = hashSetOf<String>()
    val sections = hashSetOf<String>()
    for (path in paths) {
        val page = path.substringAfterLast('/')
        if (!bundleIndex.matches(page)) continue
        val folder = path.substringBeforeLast('/', "")
        if (page.startsWith('_')) sections.add(folder)
        else if (folder.isNotEmpty()) {
            // A site may live below the repository root. Only exempt a landing page above
            // a known post folder, never a page in a post tree or an unrelated bundle.
            val abovePosts = postFolders.any { it.startsWith("$folder/") }
            val inPosts = postFolders.any { it.isEmpty() || it == folder || folder.startsWith("$it/") }
            if (!abovePosts || inPosts) bundles.add(folder)
        }
    }
    possible.removeAll { photo ->
        var folder = photo.path.substringBeforeLast('/', "")
        if (folder in sections) return@removeAll true
        while (folder.isNotEmpty() && folder !in bundles) folder = folder.substringBeforeLast('/', "")
        folder in bundles
    }
    if (possible.isEmpty()) return emptySet()
    var remaining = MAX_SCAN
    var comparisons = MAX_COMPARISONS
    for (path in paths) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val entry = tree[path]
        if (entry != null && entry.mode != 0x81a4 && entry.mode != 0x81ed) return emptySet()
        if (path.isPhoto()) continue
        val limit = minOf(remaining, MAX_FILE)
        val data = writes[path] ?: try {
            read(entry ?: return emptySet(), limit)
        } catch (_: GitError.NotLocal) {
            null
        } ?: return emptySet()
        if (data.size > limit || 0.toByte() in data) return emptySet()
        remaining -= data.size
        comparisons -= data.size.toLong() * possible.size
        if (comparisons < 0) return emptySet()
        val text = scanText(path, data) ?: return emptySet()
        possible.removeAll { mentions(text, path, it.path, paths) }
        if (possible.isEmpty()) break
    }
    return possible.mapTo(linkedSetOf()) { it.path }
}

private val escape = Regex("%[0-9A-Fa-f]{2}")

// A gallery can select a directory of resources without naming a single image.
private val selection = Regex(
    """\.resources\b|\b(?:getmatch|bytype|readdir|resources\.match|site\.static_files)\b|""" +
        """\bglob(?:sync\b|\.\w|\s*[(:<"'`])|""" +
        // A template can build the extension separately, as in '*.' + ext.
        """["'`][^"'`*\r\n]*\*\.["'`%#]|""" +
        // A mask can describe the extension itself, as in *.[jp][pn]g or *.@(jpg|png).
        """\*\.(?:(?:${binaryMedia.joinToString("|")})\b|[a-z]*[\[{*?@+!($])|""" +
        """[\w.-]/\*|/\*{1,2}(?=[^\s!*]|$)""",
    RegexOption.IGNORE_CASE,
)

// An emphasised word may end a sentence immediately before a footnote or a link.
private val referenceAfterEmphasis = Regex("""\*\.\[(?:\^[\w-]+\](?!\w)|[^\[\]\r\n]*\]\()""")

private fun scanText(path: String, bytes: ByteArray): String? {
    val source = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return null
    }
    // Avoid claiming absence in escaped HTML, CSS, templates and non-text data.
    if ("&#" in source || '\\' in source || "<base " in source.lowercase()) return null
    val decoded = try {
        if (escape.containsMatchIn(source)) URLDecoder.decode(source.replace("+", "%2B"), "UTF-8") else source
    } catch (_: IllegalArgumentException) {
        return null
    }
    if ('\uFFFD' in decoded || escape.containsMatchIn(decoded)) return null
    // Git's patterns control tracking and attributes, not galleries. Still check literal names.
    val file = path.substringAfterLast('/')
    if (file != ".gitignore" && file != ".gitattributes") {
        val markdown = file.endsWith(".md", true) || file.endsWith(".mdx", true) || file.endsWith(".markdown", true)
        for (match in selection.findAll(decoded)) {
            val at = match.range.first
            val previous = decoded.getOrNull(at - 1)
            if (markdown && (previous == '*' || previous?.isLetterOrDigit() == true) &&
                referenceAfterEmphasis.matchesAt(decoded, at)) continue
            return null
        }
    }
    return Normalizer.normalize(decoded, Normalizer.Form.NFC)
}

// Only disambiguate complete, literal relative paths that resolve to an existing file.
// Bare names and all ambiguous mentions protect every matching photo.
private val relative = Regex("""(?:^|[\s("'=])((?:\./|\.\./)[^\s"'()<>?#]+)(?=$|[\s"')<>?#])""")

private fun mentions(text: String, source: String, candidate: String, paths: Set<String>): Boolean {
    val name = Normalizer.normalize(candidate.substringAfterLast('/'), Normalizer.Form.NFC)
    var at = text.indexOf(name, ignoreCase = true)
    if (at < 0) return false
    // Template, style and embedded image links may resolve relative to the generated page.
    if (!source.endsWith(".md", ignoreCase = true)) return true
    for (match in relative.findAll(text)) {
        val link = match.groups[1]!!
        if (at < link.range.first) return true
        if (at > link.range.last) continue
        if (!link.value.endsWith("/$name") || at != link.range.last - name.length + 1) return true
        val parts = source.split('/').dropLast(1).toMutableList()
        for (part in link.value.split('/')) when (part) {
            "." -> Unit
            ".." -> if (parts.isEmpty()) return true else parts.removeAt(parts.lastIndex)
            "" -> return true
            else -> parts.add(part)
        }
        val destination = parts.joinToString("/")
        if (destination !in paths || destination == candidate) return true
        at = text.indexOf(name, link.range.last + 1, ignoreCase = true)
        if (at < 0) return false
    }
    return true
}
