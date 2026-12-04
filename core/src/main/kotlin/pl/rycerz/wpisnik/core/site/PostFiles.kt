package pl.rycerz.wpisnik.core.site

import org.eclipse.jgit.lib.FileMode
import pl.rycerz.wpisnik.core.git.TreeEntry

object PostFiles {
    /** Regular and executable Markdown blobs directly in the folder, plus direct child bundles. */
    fun of(entries: List<TreeEntry>, folder: String): List<TreeEntry> {
        val prefix = prefix(folder)
        return entries.asSequence()
            .filter { it.mode == FileMode.REGULAR_FILE.bits || it.mode == FileMode.EXECUTABLE_FILE.bits }
            .filter { includes(it.path, prefix) }
            .distinctBy { it.path }
            .sortedBy { it.path }
            .toList()
    }

    fun prefix(folder: String): String = if (folder.isEmpty()) "" else "$folder/"

    fun join(folder: String, name: String): String = prefix(folder) + name

    /** The deepest configured folder that includes this path, independent of its tree mode. */
    fun owner(path: String, folders: List<String>): String? =
        folders.asSequence().filter { includes(path, prefix(it)) }.maxByOrNull { it.length }

    private fun includes(path: String, prefix: String): Boolean {
        if (!path.startsWith(prefix)) return false
        val relative = path.substring(prefix.length)
        val slash = relative.indexOf('/')
        return if (slash < 0) {
            (relative.endsWith(".md") || relative.endsWith(".mdx")) && relative != "_index.md" && relative != "_index.mdx"
        } else {
            val name = relative.substring(slash + 1)
            slash > 0 && (name == "index.md" || name == "index.mdx")
        }
    }
}
