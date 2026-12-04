package pl.rycerz.wpisnik.core.site

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import pl.rycerz.wpisnik.core.git.TreeEntry

class PostFilesTest {
    private fun entry(path: String, mode: Int = 0x81A4) = TreeEntry(path, "0".repeat(40), mode)

    private val tree = listOf(
        entry("content/posts/a.md"),
        entry("content/posts/b.mdx"),
        entry("content/posts/_index.md"),
        entry("content/posts/_index.mdx"),
        entry("content/posts/c/index.md"),
        entry("content/posts/c/notes.md"),
        entry("content/posts/d/e/index.md"),
        entry("content/posts/link.md", 0xA000),
        entry("content/posts/sub.md", 0xE000),
        entry("content/posts/run.md", 0x81ED),
        entry("content/posts/photo.webp"),
        entry("content/posts-old/x.md"),
        entry("README.md"),
        entry("notes/n.md"),
        entry("bundle/index.mdx"),
    )

    @Test fun onePostDefinition() {
        assertEquals(
            listOf("content/posts/a.md", "content/posts/b.mdx", "content/posts/c/index.md", "content/posts/run.md"),
            PostFiles.of(tree.reversed(), "content/posts").map { it.path },
        )
        assertEquals(listOf("README.md", "bundle/index.mdx"), PostFiles.of(tree, "").map { it.path })
        // Both content/posts and content/posts/c include c/index.md.
        assertEquals(
            listOf("content/posts/c/index.md", "content/posts/c/notes.md"),
            PostFiles.of(tree, "content/posts/c").map { it.path },
        )
        assertEquals(emptyList<TreeEntry>(), PostFiles.of(tree, "content"))
        assertEquals(PostFiles.of(tree, "content/posts"), PostFiles.of(tree + tree, "content/posts"))
    }

    @Test fun rootSafePathsAndOneOwner() {
        assertEquals("", PostFiles.prefix(""))
        assertEquals("content/posts/", PostFiles.prefix("content/posts"))
        assertEquals("a.md", PostFiles.join("", "a.md"))
        assertEquals("content/posts/a.md", PostFiles.join("content/posts", "a.md"))
        val folders = listOf("", "content/posts", "content/posts/c")
        assertEquals("content/posts/c", PostFiles.owner("content/posts/c/index.md", folders))
        assertEquals("content/posts", PostFiles.owner("content/posts/c/index.md", listOf("", "content/posts")))
        assertEquals("content/posts", PostFiles.owner("content/posts/a.md", folders))
        assertEquals("", PostFiles.owner("README.md", folders))
        assertEquals("", PostFiles.owner("bundle/index.mdx", folders))
        assertNull(PostFiles.owner("content/posts/d/e/index.md", folders))
        assertNull(PostFiles.owner("content/posts/_index.md", folders))
    }
}
