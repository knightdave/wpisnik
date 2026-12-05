package pl.rycerz.wpisnik.core.site

import java.nio.file.Files
import java.nio.file.Path
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry

class FixtureTree(val files: Map<String, ByteArray>) {
    val entries get() = files.map { (p, b) -> TreeEntry(p, Publishers.blobId(b), 0x81A4) }.sortedBy { it.path }
    val paths get() = files.keys
    fun read(path: String): ByteArray? = files[path]

    companion object {
        fun resource(dir: String): FixtureTree {
            val url = requireNotNull(FixtureTree::class.java.getResource("/fixtures/$dir")) { "Missing fixture: $dir" }
            val root = Path.of(url.toURI())
            val files = mutableMapOf<String, ByteArray>()
            Files.walk(root).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { path ->
                    val name = root.relativize(path).joinToString("/")
                    files[name] = Files.readAllBytes(path)
                }
            }
            return FixtureTree(files)
        }

        fun of(vararg files: Pair<String, String>) = FixtureTree(files.associate { it.first to it.second.toByteArray() })

        /** A Hugo folder: four newer TOML posts (a typed constant, tags in two) and three older YAML posts with block tags. */
        val MIXED_FORMATS = of("hugo.toml" to "",
            *(1..4).map { i -> "content/posts/t$i.md" to "+++\ntitle = \"T$i\"\ndate = 2026-01-1${i}T10:00:00+01:00\nfeatured = false\n" +
                (if (i > 2) "tags = [\"a\"]\n" else "") + "+++\n\nx\n" }.toTypedArray(),
            *(1..3).map { i -> "content/posts/y$i.md" to "---\ntitle: 'Y$i'\ndate: 2025-01-0${i}T10:00:00+01:00\ntags:\n  - a\n---\n\nx\n" }.toTypedArray())
    }
}
