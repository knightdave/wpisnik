package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.lib.FileMode
import org.junit.Assert.*
import org.junit.Test

class SubmodulesTest {
    private val parent = "https://git.example.org:8443/team/site.git"
    private val tip = "1".repeat(40)
    private val link = TreeEntry("content/en", "2".repeat(40), FileMode.GITLINK.bits)
    private val source = "[submodule \"Writing\"]\n path = content/en\n url = ../posts.git\n"
    private val check = CheckResult("main", listOf("main", "pages", "posts/one"), true, true)

    private fun selected(
        config: String = source,
        parentUrl: String = parent,
        folder: String = "content/en/posts",
        module: TreeEntry = link,
        mode: Int = FileMode.REGULAR_FILE.bits,
        bytes: ByteArray = config.encodeToByteArray(),
        read: (TreeEntry, Int) -> ByteArray? = { _, _ -> bytes },
    ): Submodule? {
        val modules = TreeEntry(".gitmodules", Publishers.blobId(bytes), mode)
        return selectedSubmodule(parentUrl, "pages", tip, folder, listOf(module, modules), read)
    }

    @Test fun onlyAnExplicitFolderAtOrBelowTheLinkReadsTheExactLocalMapping() {
        for (folder in listOf("", "content", "content/english", "photos")) {
            assertNull(selected(folder = folder) { _, _ -> error("unrelated link") })
        }
        var reads = 0
        val mapping = selected(folder = link.path) { entry, limit ->
            assertEquals(".gitmodules", entry.path)
            assertEquals(64 * 1024, limit)
            reads++
            source.encodeToByteArray()
        }!!
        assertEquals(1, reads)
        assertEquals(link.path, mapping.path)
        assertEquals(link.blobId, mapping.pin)
        assertEquals(tip, mapping.parentTip)
        assertEquals("posts", mapping.childPath("content/en/posts", emptyList()))
        assertEquals("", mapping.childPath(link.path, emptyList()))
        val nested = link.copy(path = "posts/year")
        assertEquals("posts/yearly", mapping.childPath("content/en/posts/yearly", listOf(nested)))
        for (folder in listOf("content/en/posts/year", "content/en/posts/year/one")) {
            assertThrows(NestedSubmodule::class.java) { mapping.childPath(folder, listOf(nested)) }
        }
        assertThrows(IllegalArgumentException::class.java) { mapping.childPath("content/english", emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { selected(module = link.copy(mode = FileMode.SYMLINK.bits)) }
        assertThrows(IllegalArgumentException::class.java) { selected(mode = FileMode.SYMLINK.bits) }
        assertThrows(IllegalArgumentException::class.java) { selected { _, _ -> null } }
        assertThrows(IllegalArgumentException::class.java) { selected { _, _ -> (source + "\n").encodeToByteArray() } }
        assertThrows(IllegalArgumentException::class.java) { selected(source + "#" + "x".repeat(65536)) }
        assertThrows(IllegalArgumentException::class.java) { selected(bytes = byteArrayOf(-1)) }
    }

    @Test fun ambiguousSectionsAndPathsAreRejectedWithoutFollowingDirectives() {
        val header = source.substringBefore('\n')
        for (extra in listOf("branch = pages", "url = ../other.git", header)) {
            assertThrows(extra, IllegalArgumentException::class.java) {
                selected(source.replace(header, "$header $extra"))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            selected(source.replace(header, "$header\rbranch = pages"))
        }
        assertEquals("pages", selected((source + " branch = pages\n").replace("\n", "\r\n"))!!.branch)
        for (comment in listOf("# documents", "; another ]")) {
            assertEquals("pages", selected(source.replace(header, "$header $comment") + " branch = pages\n")!!.branch)
        }
        val extras = " update = !ignored\n[include]\n path = /ignored\n[core]\n sshCommand = ignored\n"
        assertEquals(selected()!!.url, selected(source + extras)!!.url)
        for (config in listOf(
            "", "not a config", source.substringBefore(" url"),
            source.replace("content/en", "content/english"), source + " url = ../different\n",
            source + " path = content/en\n", source + " branch = pages\n branch = main\n",
            source.replace(" url", "[submodule \"Writing\"]\n url"),
            source + source.replace("Writing", "Other"), source + "\u0000", source + " branch\n",
            source.replace(" path = content/en", " path"), source.replace(" url = ../posts.git", " url"),
        )) assertThrows(IllegalArgumentException::class.java) { selected(config) }
        for (path in listOf("../child", "/content/en", "content//en", "content/./en", "content/en/.git/index")) {
            assertThrows(IllegalArgumentException::class.java) { selected(folder = path) }
        }
    }

    @Test fun relativeAddressesUseTheRepositoryAsADirectoryIncludingForScp() {
        assertEquals("git@host:~ola/posts.git", selected(parentUrl = "git@host:~ola/site.git")!!.url)
        assertEquals("git@host:/srv/site/posts.git", selected(parentUrl = "git@host:/srv/site/.git")!!.url)
        assertThrows(IllegalArgumentException::class.java) {
            selected(source.replace("../posts.git", "git@host:/srv/site.git"), "git@host:/srv/site/.git")
        }
        for (alias in listOf("~/site.git", "~git/site.git")) {
            assertThrows(IllegalArgumentException::class.java) {
                selected(source.replace("../posts.git", "git@host:$alias"), "git@host:site.git")
            }
        }
        assertEquals("git@host:posts/.git", selected(source.replace("../posts.git", "../posts/.git"), "git@host:site.git")!!.url)
        for (root in listOf("https://git.example.org:8443/", "ssh://writer@git.example.org:2222/",
            "git@git.example.org:", "git@git.example.org:/")) {
            val base = root + "team/site.git"
            for ((address, result) in listOf("./photos.git" to "team/site.git/photos.git",
                "../posts.git" to "team/posts.git", "../../shared/posts.git" to "shared/posts.git",
                ".././stories.git" to "team/stories.git", "./news/" to "team/site.git/news")) {
                assertEquals(root + result, selected(source.replace("../posts.git", address), "$base/")!!.url)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { selected(source.replace("../posts.git", "\u2003../posts.git")) }
        for (address in listOf("../../../x", "../a/../b", "//host/path", "other.git", "../.git",
            "http://git.example.org/public", "file:///tmp/site", "ext::command", "https://name@git.example.org/x",
            "ssh://a:b@git.example.org/x", "git://a@git.example.org/x", "https://git.example.org/x?token",
            "https://git.example.org/%2e%2e/site", "../site.git", "ssh://git@GIT.example.org/team/site")) {
            assertThrows(address, IllegalArgumentException::class.java) { selected(source.replace("../posts.git", address)) }
        }
    }

    @Test fun anonymousAddressesRequireAnExplicitWritableRemoteForTheSameChild() {
        val anonymous = "git://other.example.org:9418/blog.git"
        val module = selected(source.replace("../posts.git", anonymous))!!
        assertEquals(anonymous, module.url)
        for (other in listOf(null, anonymous, parent, "https://elsewhere.example.org/blog.git",
            "https://other.example.org/site.git")) {
            assertThrows(IllegalArgumentException::class.java) { module.destination(other) }
        }
        val secure = module.destination("git@other.example.org:blog.git")
        assertThrows(IllegalArgumentException::class.java) { module.bind(secure, check.copy(canPush = false)) }
        assertEquals(secure, module.bind(secure, check).remote)
        fun address(url: String) = requireNotNull(RemoteAddress.parse(url))
        assertTrue(secure.canShareAccessWith(address("ssh://git@other.example.org:22/site.git")))
        for (different in listOf("ana@other.example.org:site.git", "git@elsewhere.example.org:site.git",
            "ssh://git@other.example.org:2222/site.git", "https://other.example.org:22/site.git")) {
            assertFalse(secure.canShareAccessWith(address(different)))
        }
        assertTrue(address(parent).canShareAccessWith(selected()!!.destination()))
        assertFalse(address(parent).canShareAccessWith(address("https://git.example.org/team/posts.git")))
        assertThrows(IllegalArgumentException::class.java) { selected()!!.bind(secure, check) }
    }

    @Test fun declaredBranchWinsAndDefaultBranchIsFrozenOnSetup() {
        fun bind(branch: String?, frozen: String? = null, result: CheckResult = check): String {
            val module = selected(source + (branch?.let { " branch = $it\n" } ?: ""))!!
            return module.bind(module.destination(), result, frozen).branch
        }
        assertEquals("pages", bind("."))
        assertEquals("posts/one", bind("posts/one"))
        assertEquals("main", bind(null))
        assertEquals("main", bind(null, "main", check.copy(headBranch = "pages")))
        assertThrows(IllegalArgumentException::class.java) { bind(".", "main") }
        assertThrows(IllegalArgumentException::class.java) { bind(null, "old") }
        assertEquals("pages", bind("\tpages"))
        for (space in listOf('\u2003', '\u2028', '\u000b', '\u000c')) {
            assertThrows(IllegalArgumentException::class.java) { bind("${space}pages") }
        }
        assertThrows(IllegalArgumentException::class.java) { bind("") }
        assertThrows(IllegalArgumentException::class.java) { bind("\"\"") }
        for (name in listOf("HEAD", "-topic", "a..b", "a.lock", "refs/heads/main", "missing", "a b", "a~1")) {
            assertThrows(name, IllegalArgumentException::class.java) { bind(name, result = check.copy(branches = listOf(name).filter { it != "missing" })) }
        }
    }
}
