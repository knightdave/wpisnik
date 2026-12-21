package pl.rycerz.wpisnik.core.git

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Random

data class SiteFile(val path: String, val content: ByteArray, val blobId: String)

data class SiteRepo(
    val dir: File, val tip: String, val posts: List<SiteFile>, val images: List<SiteFile>, val gitlink: String?,
    val belowLimit: SiteFile, val atLimit: SiteFile,
)

object SiteRepoBuilder {
    const val POSTS = 12
    const val IMAGES = 3
    const val IMAGE_BYTES = 300_000
    const val BELOW_LIMIT_PATH = "docs/below-limit.webp"
    const val AT_LIMIT_PATH = "docs/at-limit.md"
    const val GITLINK_PATH = "themes/basic"
    const val GITLINK_ID = "0123456789abcdef0123456789abcdef01234567"

    /** Build root/<name>.git, with four commits on main (HEAD) and preview at the third. */
    fun build(root: File, name: String, allowFilter: Boolean = true, withSubmodule: Boolean = false): SiteRepo {
        fixtureRepoName(name)
        val dir = Files.createDirectories(root.toPath()).toRealPath().resolve("$name.git").toFile()
        require(Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) { "Fixture repository already exists" }
        if (name == "site" && allowFilter && !withSubmodule) return standard.restore(dir)
        return create(dir, name, allowFilter, withSubmodule)
    }

    // Only the starting bytes are shared. Each server can change its own refs, config and files.
    private val standard by lazy {
        val root = Files.createTempDirectory("wpisnik-seed-").toFile()
        try {
            Snapshot(create(root.resolve("site.git"), "site", allowFilter = true, withSubmodule = false))
        } finally {
            check(root.deleteRecursively()) { "Could not remove temporary fixture repository" }
        }
    }

    private class Snapshot(private val site: SiteRepo) {
        private val entries = site.dir.walkTopDown().drop(1).map { file ->
            file.relativeTo(site.dir).path to if (file.isDirectory) null else file.readBytes()
        }.toList()

        fun restore(dir: File): SiteRepo {
            val root = Files.createDirectory(dir.toPath())
            for ((path, bytes) in entries) {
                if (bytes == null) Files.createDirectory(root.resolve(path))
                else Files.write(root.resolve(path), bytes, CREATE_NEW)
            }
            fun fresh(file: SiteFile) = file.copy(content = file.content.copyOf())
            return site.copy(
                dir = dir, posts = site.posts.map(::fresh), images = site.images.map(::fresh),
                belowLimit = fresh(site.belowLimit), atLimit = fresh(site.atLimit),
            )
        }
    }

    private fun create(dir: File, name: String, allowFilter: Boolean, withSubmodule: Boolean): SiteRepo {
        val work = Files.createTempDirectory("wpisnik-site-").toFile()
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
        val random = Random(ByteBuffer.wrap(digest).long)
        try {
            val pending = mutableListOf<String>()
            fun write(path: String, content: ByteArray) {
                val file = work.resolve(path)
                file.parentFile.mkdirs()
                file.writeBytes(content)
                pending += path
            }
            fun commit(n: Int, message: String) {
                GitProcess.run(work, "add", "--", *pending.toTypedArray())
                pending.clear()
                val date = "2026-01-0${n}T12:00:00Z"
                GitProcess.run(
                    work, "-c", "commit.gpgsign=false", "commit", "-qm", message,
                    env = mapOf("GIT_AUTHOR_DATE" to date, "GIT_COMMITTER_DATE" to date),
                )
            }

            GitProcess.run(work, "init", "-q", "-b", "main", "--object-format=sha1", "--template=")
            write("README.md", "# Site fixture\n".toByteArray())
            write("package.json", "{\"name\":\"site\"}\n".toByteArray())
            write("astro.config.mjs", "export default {};\n".toByteArray())
            commit(1, "Create site")

            val posts = (1..POSTS).associate { n ->
                val number = n.toString().padStart(2, '0')
                "src/content/post/post-$number.md" to post(number)
            }.toMutableMap()
            posts.entries.take(6).forEach { (path, content) -> write(path, content) }
            commit(2, "Add first posts")
            posts.entries.drop(6).forEach { (path, content) -> write(path, content) }
            val images = List(IMAGES) {
                val content = ByteArray(IMAGE_BYTES).also(random::nextBytes)
                val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
                val path = "public/media/${sha.take(2)}/${sha.substring(2, 4)}/${sha.substring(4, 6)}/$sha.webp"
                write(path, content)
                path to content
            }
            val below = ByteArray(102_399).also(random::nextBytes)
            val at = "${"x".repeat(99)}\n".repeat(1_024).toByteArray()
            write(BELOW_LIMIT_PATH, below)
            write(AT_LIMIT_PATH, at)
            commit(3, "Add remaining posts and media")
            GitProcess.run(work, "branch", "preview")

            val last = posts.keys.last()
            val edited = posts.getValue(last) + "A final sentence was added.\n".toByteArray()
            posts[last] = edited
            write(last, edited)
            if (withSubmodule) {
                write(".gitmodules", "[submodule \"$GITLINK_PATH\"]\n\tpath = $GITLINK_PATH\n\turl = https://example.invalid/theme.git\n".toByteArray())
                GitProcess.run(work, "update-index", "--add", "--cacheinfo", "160000,$GITLINK_ID,$GITLINK_PATH")
            }
            commit(4, "Edit the last post")

            GitProcess.run(null, "clone", "--bare", "--no-local", "--template=", work.path, dir.path)
            GitProcess.run(dir, "config", "--remove-section", "remote.origin")
            GitProcess.run(dir, "config", "gc.auto", "0")
            GitProcess.run(dir, "config", "core.logAllRefUpdates", "always")
            if (allowFilter) {
                GitProcess.run(dir, "config", "uploadpack.allowFilter", "true")
                GitProcess.run(dir, "config", "uploadpack.allowReachableSHA1InWant", "true")
            }
            val paths = posts.keys.toList() + images.map { it.first } + listOf(BELOW_LIMIT_PATH, AT_LIMIT_PATH)
            val ids = GitProcess.text(dir, "rev-parse", "main", *paths.map { "main:$it" }.toTypedArray()).lines()
            check(ids.size == paths.size + 1)
            val blobs = paths.zip(ids.drop(1)).toMap()
            fun siteFile(path: String, content: ByteArray) = SiteFile(path, content, blobs.getValue(path))
            return SiteRepo(
                dir, ids.first(),
                posts.map { (path, content) -> siteFile(path, content) },
                images.map { (path, content) -> siteFile(path, content) },
                GITLINK_ID.takeIf { withSubmodule }, siteFile(BELOW_LIMIT_PATH, below), siteFile(AT_LIMIT_PATH, at),
            )
        } finally {
            check(work.deleteRecursively()) { "Could not remove temporary fixture worktree" }
        }
    }

    private fun post(n: String) = (
        "---\ntitle: \"Post $n\"\ndescription: \"Entry $n\"\npublishDate: 2026-01-${n}T10:00:00Z\n" +
            "tags: [\"microblog\"]\n---\n\n" +
            "This is a fixture post. Its words are invented. The site exists only for tests.\n"
        ).toByteArray()
}
