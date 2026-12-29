package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.storage.pack.PackConfig
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.storage.file.WindowCacheConfig
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.time.OffsetDateTime
import java.util.Random

@RunWith(Parameterized::class)
class JGitPublisherWriteTest(transport: String) : JGitPublisherTestBase(transport) {
    companion object { @JvmStatic @Parameterized.Parameters(name = "{0}") fun transports() = listOf("http", "ssh") }

    private val author = Identity("Test Author", "author@example.invalid")
    private val time = OffsetDateTime.parse("2026-12-02T10:15:00+01:00")
    private fun image(seed: Long) = ByteArray(300_000).also { Random(seed).nextBytes(it) }
    private fun post(n: Int) = "---\ntitle: \"New $n\"\n---\n\nText $n.\n".toByteArray()
    private fun change(msg: String, writes: Map<String, ByteArray>, deletes: Set<String> = emptySet(), expect: Map<String, String?> = emptyMap()) =
        Change(msg, writes, deletes, expect, time)
    private fun serverBlob(path: String) = GitProcess.run(site.dir, "cat-file", "blob", "main:$path")
    private fun synced(dir: File = tmp.newFolder()) = Publishers.open(dir, remote(), trustAll).also { it.sync() }
    private fun packNames(dir: File) = File(dir, "objects/pack").list()!!.filter { it.endsWith(".pack") }.toSet()
    private fun looseObjects(dir: File) = File(dir, "objects").listFiles { f -> f.name.matches(Regex("[0-9a-f]{2}")) }!!
        .flatMap { d -> d.list()!!.map { d.name + it } }.toSet()

    /** For a rule that no transport changes: the HTTP run is enough. */
    private fun once() = assumeTrue(transport == "http")

    @Test fun preparationIsLocalReproducibleAndBoundToTheOriginalTip() {
        once()
        val bytes = post(2)
        val changes: List<Change>
        val commits = synced().use { publisher ->
            val base = publisher.syncedTip()!!
            val add = change("write", mapOf("note.md" to bytes), expect = mapOf("note.md" to null))
                .copy(expectedTip = base, writeModes = mapOf("note.md" to 0x81ed))
            val remove = change("remove", emptyMap(), setOf("README.md")).copy(expectedTip = base)
            changes = listOf(add, remove)
            val ready = publisher.prepare(changes, author) as Preparation.Ready
            assertEquals(0, server.pushSessions)
            assertEquals(base, publisher.syncedTip())
            val (first, last) = ready.commits
            assertEquals(PreparedCommit(base, first.id, author, time, "write",
                listOf(TreeEntry("note.md", Publishers.blobId(bytes), 0x81ed)), emptyList()), first)
            assertEquals(PreparedCommit(first.id, last.id, author, time, "remove", emptyList(), listOf("README.md")), last)
            ready.commits
        }
        synced().use { publisher ->
            val restored = publisher.prepare(changes, author) as Preparation.Ready
            assertEquals(commits, restored.commits)
            val moved = server.commitDirect("site", "other.md", post(5))
            assertEquals(PublishResult.Moved(moved), restored.push())
            assertEquals(moved, publisher.syncedTip())
            assertThrows(IllegalStateException::class.java) { restored.push() }
            assertEquals(1, server.pushSessions)
            assertEquals(moved, server.git("site", "rev-parse", "main"))
            assertNull(publisher.read("note.md"))
        }
    }

    @Test fun guardedBatchNeverRebuildsADeletionOnAnotherRevision() {
        once()
        synced().use { publisher ->
            val base = publisher.syncedTip()!!
            val file = site.images.first()
            val photo = file.path
            val creation = change("write", mapOf("note.md" to post(2)), expect = mapOf("note.md" to null))
            val removal = change("delete", emptyMap(), deletes = setOf(photo), expect = mapOf(photo to file.blobId))
                .copy(expectedTip = base, expectedModes = mapOf(photo to 0x81a4))
            val moved = server.commitDirect("site", "README.md", "See $photo\n".encodeToByteArray())
            assertEquals(PublishResult.Moved(moved), publisher.publish(listOf(creation, removal), author))
            assertEquals(1, server.pushSessions)
            assertEquals(moved, publisher.syncedTip())
            assertEquals(moved, server.git("site", "rev-parse", "main"))
            assertArrayEquals(file.content, serverBlob(photo))
            assertNull(publisher.read("note.md"))
            assertEquals(PublishResult.Moved(moved), publisher.publish(listOf(removal), author))
            assertEquals(1, server.pushSessions)
            assertThrows(IllegalArgumentException::class.java) {
                publisher.publish(listOf(creation.copy(expectedTip = moved), removal), author)
            }
            assertEquals(1, server.pushSessions)
        }
    }

    @Test fun guardedChangesCheckTheModeAndCanPreserveAnExecutableWhenWriting() {
        once()
        synced().use { publisher ->
            val path = "README.md"
            val before = publisher.list().single { it.path == path }
            val change = change("update", mapOf(path to post(3)), expect = mapOf(path to before.blobId))
                .copy(expectedTip = publisher.syncedTip(), expectedModes = mapOf(path to 0x81ed))
            assertEquals(PublishResult.Stale(0, path, before.blobId), publisher.publish(listOf(change), author))
            for (bad in listOf(
                change.copy(expectedTip = "invalid"),
                change.copy(expectedModes = mapOf(path to 0xa000)),
                change.copy(expectedModes = mapOf("unset.md" to 0x81a4)),
                change.copy(writeModes = mapOf(path to 0xa000)),
                change.copy(writeModes = mapOf("unset.md" to 0x81a4)),
            )) assertThrows(IllegalArgumentException::class.java) { publisher.publish(listOf(bad), author) }
            assertEquals(0, server.pushSessions)
            val write = change.copy(expectedModes = mapOf(path to before.mode), writeModes = mapOf(path to 0x81ed))
            val result = publisher.publish(listOf(write), author) as PublishResult.Done
            assertEquals("100755 blob ${Publishers.blobId(post(3))}\t$path", server.git("site", "ls-tree", result.tip, path))
            val delete = change("delete", emptyMap(), setOf(path), mapOf(path to Publishers.blobId(post(3))))
                .copy(expectedTip = result.tip, expectedModes = mapOf(path to 0x81ed))
            assertTrue(publisher.publish(listOf(delete), author) is PublishResult.Done)
            assertNull(publisher.read(path))
        }
    }

    @Test fun finalPhotoPathsUseExactFilteredRulesAndOnlyKnownCopiesCanReusePointers() {
        once()
        synced().use { publisher ->
            val rules = ("#".repeat(110_000) + "\n*.webp filter=lfs\n").encodeToByteArray()
            server.commitDirect("site", "posts/renamed/.gitattributes", rules)
            publisher.sync()
            val tree = publisher.list().associateBy { it.path }
            val raw = byteArrayOf(1, 0, 9)
            val outside = "posts/bay/photo.webp"
            val inside = "posts/renamed/photo.webp"
            val copy = "posts/renamed/other.webp"
            val pointer = LfsPointer.forUpload(raw)!!.bytes()
            var fetched = 0
            val plan = publisher.planPhotos(tree, mapOf(outside to raw, inside to raw, copy to pointer),
                setOf(copy)) { fetched++ }
            assertEquals(1, fetched)
            assertArrayEquals(raw, plan.getValue(outside).bytes)
            assertNull(plan.getValue(outside).upload)
            assertArrayEquals(raw, plan.getValue(inside).upload)
            assertArrayEquals(pointer, plan.getValue(inside).bytes)
            assertArrayEquals(pointer, plan.getValue(copy).bytes)
            assertNull(plan.getValue(copy).upload)
            for ((path, known) in listOf(outside to setOf(outside), inside to emptySet())) {
                assertThrows(LfsFailure::class.java) {
                    publisher.planPhotos(tree, mapOf(path to pointer), known) { fail("Already fetched") }
                }
            }
        }
    }

    @Test fun exactBlobAccessKeepsTheOpenedBytesAfterThePathChanges() {
        once()
        val dir = tmp.newFolder()
        synced(dir).use { publisher ->
            val image = site.images.first()
            val opened = publisher.list().single { it.path == image.path }
            repo(dir).use { assertFalse(it.objectDatabase.has(ObjectId.fromString(opened.blobId))) }
            val moved = server.commitDirect("site", image.path, post(9))
            publisher.sync()
            assertArrayEquals(post(9), publisher.read(image.path))
            assertNull(publisher.fetchBlob(opened.copy(mode = 0xa000), image.content.size))
            assertNull(publisher.fetchBlob(opened.copy(blobId = "bad"), image.content.size))
            assertNull(publisher.readLocal(opened, image.content.size))
            assertArrayEquals(image.content, publisher.fetchBlob(opened, image.content.size))
            assertArrayEquals(image.content, publisher.readLocal(opened, image.content.size))
            assertNull(publisher.fetchBlob(opened, image.content.size - 1))
            assertEquals(moved, publisher.syncedTip())
            assertArrayEquals(post(9), publisher.read(image.path))
            assertTrue(dir.listFiles()!!.none { it.name.startsWith("side") })
        }
    }

    @Test fun fetchGetsAFilteredBlobThroughASideRepository() {
        val dir = tmp.newFolder()
        synced(dir).use { p ->
            val img = site.images[0]
            assertArrayEquals(img.content, p.fetch(listOf(img.path, "no/such.webp"))[img.path])
            assertEquals(setOf(img.path), p.fetch(listOf(img.path, "no/such.webp")).keys)
            assertArrayEquals(img.content, p.read(img.path))
            assertEquals(listOf("refs/remotes/origin/main"), repo(dir).use { db -> db.refDatabase.refs.map { it.name } })
            assertTrue(dir.listFiles()!!.none { it.name.startsWith("side") })
        }
    }

    @Test fun fetchUsesTheSameFilterPolicyAsSync() {
        server.git("site", "config", "uploadpackfilter.blob:none.allow", "false")
        server.git("site", "config", "uploadpackfilter.blob:limit.allow", "true")
        val dir = tmp.newFolder()
        synced(dir).use { publisher ->
            val img = site.images.first()
            assertArrayEquals(img.content, publisher.fetch(listOf(img.path))[img.path])

            server.close()
            assertThrows(GitError.NoConnection::class.java) { publisher.fetch(listOf(site.images[1].path)) }
            assertTrue(dir.listFiles()!!.none { it.name.startsWith("side-") })
            assertArrayEquals(img.content, publisher.read(img.path))
        }
    }

    @Test fun downloadedStreamingBlobCanBeReadOffline() {
        once()
        val dir = tmp.newFolder()
        val img = site.images.first()
        val defaults = WindowCacheConfig()
        WindowCacheConfig().apply { streamFileThreshold = 32 * 1024 }.install()
        try {
            synced(dir).use { publisher ->
                assertArrayEquals(img.content, publisher.fetch(listOf(img.path))[img.path])
            }
            repo(dir).use { db -> assertTrue(db.open(ObjectId.fromString(img.blobId)).isLarge) }
            server.close()
            Publishers.open(dir, remote(), trustAll).use { publisher ->
                assertArrayEquals(img.content, publisher.read(img.path))
                assertArrayEquals(img.content, publisher.fetch(listOf(img.path))[img.path])
            }
        } finally {
            defaults.install()
        }
    }

    @Test fun invalidUnicodePathsAreRejectedBeforePublish() {
        once()
        val valid = "notes/🌱.md"
        val invalid = "notes/" + Char.MIN_HIGH_SURROGATE + ".md"
        val question = "notes/?.md"
        server.commitDirect("site", question, post(1))
        synced().use { publisher ->
            assertNull(publisher.read(invalid))
            assertTrue(publisher.fetch(listOf(invalid)).isEmpty())
            for (c in listOf(change("invalid write", mapOf(invalid to post(2))),
                    change("invalid delete", emptyMap(), deletes = setOf(invalid)),
                    change("invalid expectation", mapOf(valid to post(2)), expect = mapOf(invalid to null)))) {
                assertThrows(IllegalArgumentException::class.java) { publisher.publish(listOf(c), author) }
            }
            assertEquals(0, server.pushSessions)
            assertTrue(publisher.publish(listOf(change("valid name", mapOf(valid to post(2)))), author) is PublishResult.Done)
            assertArrayEquals(post(1), publisher.read(question))
            assertArrayEquals(post(2), publisher.read(valid))
        }
    }

    @Test fun retryAfterAcceptedPushRepairsLockedLocalTrackingRef() {
        once()
        val dir = tmp.newFolder()
        val path = "notes/retry.md"
        val batch = listOf(change("write", mapOf(path to post(1)), expect = mapOf(path to null)),
            change("edit", mapOf(path to post(2)), expect = mapOf(path to Publishers.blobId(post(1)))))
        synced(dir).use { publisher ->
            val before = server.reflogCount("site")
            val lock = File(dir, "refs/remotes/origin/main.lock")
            assertTrue(lock.createNewFile())
            try {
                assertThrows(GitError.Unexpected::class.java) { publisher.publish(batch, author) }
            } finally {
                assertTrue(lock.delete())
            }
            val accepted = server.git("site", "rev-parse", "main")
            assertEquals(before + 1, server.reflogCount("site"))
            assertNull(publisher.read(path))
            val recovered = publisher.publish(batch, author) as PublishResult.Done
            assertEquals(accepted, recovered.tip)
            assertEquals(listOf(server.git("site", "rev-parse", "main^"), accepted), recovered.commits)
            assertEquals(1, recovered.pushes)
            assertEquals(2, server.pushSessions)
            assertEquals(before + 1, server.reflogCount("site"))
            assertArrayEquals(post(2), publisher.read(path))
        }
    }

    @Test fun publishMakesOneCommitPerChangeAndOnePush() {
        val before = server.reflogCount("site")
        val img = image(1); val imgPath = "public/media/new/a.webp"
        val r = synced().use { it.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1), imgPath to img)),
                                                 change("post: New 2", mapOf("src/content/post/new-2.md" to post(2)))), author) } as PublishResult.Done
        assertEquals(2, r.commits.size)
        assertEquals(1, r.pushes); assertEquals(1, server.pushSessions)                          // Contract addition 16
        assertEquals(r.tip, server.git("site", "rev-parse", "main"))
        assertEquals(before + 1, server.reflogCount("site"))
        assertEquals(listOf("post: New 2", "post: New 1"), server.git("site", "log", "-2", "--format=%s").lines())
        assertEquals("Test Author|author@example.invalid|2026-12-02T10:15:00+01:00", server.git("site", "log", "-1", "--format=%an|%ae|%aI"))
        assertArrayEquals(img, serverBlob(imgPath)); assertArrayEquals(post(2), serverBlob("src/content/post/new-2.md"))
        server.git("site", "fsck", "--full")
    }

    @Test fun publishNeverNeedsTheAbsentBlobs() {
        once()
        val dir = tmp.newFolder()
        val newPath = "src/content/post/new-1.md"
        val result = synced(dir).use { it.publish(listOf(change("post: New 1", mapOf(newPath to post(1)))), author) } as PublishResult.Done
        assertEquals(result.tip, server.git("site", "rev-parse", "main"))
        assertArrayEquals(post(1), serverBlob(newPath))
        repo(dir).use { db -> site.images.forEach { assertFalse(db.objectDatabase.has(ObjectId.fromString(it.blobId))) } }
        site.images.forEach { assertArrayEquals(it.content, serverBlob(it.path)) }
        server.git("site", "fsck", "--full")
    }

    @Test fun replaceAndDeleteTouchOnlyTheirPaths() {
        once()
        val lsBefore = server.git("site", "ls-tree", "-r", "main").lines()
        val edited = site.posts[0].path; val gone = site.posts[1].path
        synced().use { it.publish(listOf(change("edit: Post 01", mapOf(edited to post(9)), deletes = setOf(gone))), author) }
        val lsAfter = server.git("site", "ls-tree", "-r", "main").lines()
        assertEquals(lsBefore.filterNot { it.endsWith("\t$edited") || it.endsWith("\t$gone") }, lsAfter.filterNot { it.endsWith("\t$edited") })
        assertArrayEquals(post(9), serverBlob(edited))
        // Contract addition 19: a tracked empty subtree, which the index would drop, makes publish refuse before any push
        val empty = GitProcess.run(site.dir, "mktree").decodeToString().trim()                    // the empty tree
        val withEmpty = GitProcess.run(site.dir, "mktree", stdin = GitProcess.run(site.dir, "ls-tree", "main") + "040000 tree $empty\tkeep\n".toByteArray()).decodeToString().trim()
        server.git("site", "update-ref", "refs/heads/main", server.git("site", "commit-tree", withEmpty, "-p", "main", "-m", "empty dir"))
        val tip = server.git("site", "rev-parse", "main"); val sessions = server.pushSessions
        synced().use { p -> assertThrows(GitError.Unexpected::class.java) { p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) } }
        assertEquals(tip, server.git("site", "rev-parse", "main")); assertEquals(sessions, server.pushSessions)
    }

    @Test fun reusingAnExistingImageRejectsALinkToTheSameBlobAfterARebuild() {
        once()
        synced().use { publisher ->
            val path = "README.md"
            val blob = server.git("site", "rev-parse", "main:$path")
            val entries = server.git("site", "ls-tree", "main").lines().map { entry ->
                if (entry.endsWith("\t$path")) "120000 blob $blob\t$path" else entry
            }
            val tree = GitProcess.run(site.dir, "mktree", stdin = entries.joinToString("\n", postfix = "\n").toByteArray())
                .decodeToString().trim()
            val moved = server.git("site", "commit-tree", tree, "-p", "main", "-m", "link fixture")
            server.git("site", "update-ref", "refs/heads/main", moved)
            val post = change("reuse", mapOf("note.md" to post(2)), expect = mapOf(path to blob, "note.md" to null))
                .copy(requireRegular = setOf(path))
            assertEquals(PublishResult.Stale(0, path, blob), publisher.publish(listOf(post), author))
            assertEquals(moved, server.git("site", "rev-parse", "main"))
        }
    }

    @Test fun replacingAnExecutableRetainsItsMode() {
        once()
        val path = "README.md"
        val entries = server.git("site", "ls-tree", "main").lines().map { entry ->
            if (entry.endsWith("\t$path")) "100755" + entry.substringAfter("100644") else entry
        }
        val tree = GitProcess.run(site.dir, "mktree", stdin = entries.joinToString("\n", postfix = "\n").toByteArray())
            .decodeToString().trim()
        val base = server.git("site", "commit-tree", tree, "-p", "main", "-m", "executable fixture")
        server.git("site", "update-ref", "refs/heads/main", base)
        synced().use { publisher ->
            val result = publisher.publish(listOf(change("edit executable", mapOf(path to post(2)))), author) as PublishResult.Done
            assertEquals("100755 blob ${Publishers.blobId(post(2))}\t$path", server.git("site", "ls-tree", result.tip, path))
        }
    }

    @Test fun submoduleLinkSurvivesAPublish() {
        val sub = SiteRepoBuilder.build(server.root, "withsub", withSubmodule = true)
        val linkBefore = server.git("withsub", "ls-tree", "main", SiteRepoBuilder.GITLINK_PATH)
        val modulesBefore = server.git("withsub", "rev-parse", "main:.gitmodules")
        Publishers.open(tmp.newFolder(), remote("withsub"), trustAll).use {
            it.sync()
            val link = SiteRepoBuilder.GITLINK_PATH
            assertEquals(PublishResult.Stale(0, link, SiteRepoBuilder.GITLINK_ID), it.publish(listOf(change("x", mapOf("$link/x.md" to post(3)))), author))
            assertEquals(PublishResult.Stale(0, link, SiteRepoBuilder.GITLINK_ID), it.publish(listOf(change("x", emptyMap(), deletes = setOf(link))), author))
            val path = "src/content/post/new-1.md"
            val result = it.publish(listOf(change("post: New 1", mapOf(path to post(1)))), author) as PublishResult.Done
            assertEquals(result.tip, server.git("withsub", "rev-parse", "main"))
            assertArrayEquals(post(1), GitProcess.run(sub.dir, "cat-file", "blob", "main:$path"))
        }
        assertEquals(linkBefore, server.git("withsub", "ls-tree", "main", SiteRepoBuilder.GITLINK_PATH))
        assertEquals(modulesBefore, server.git("withsub", "rev-parse", "main:.gitmodules"))
        assertEquals(SiteRepoBuilder.GITLINK_ID, sub.gitlink)
        if (transport == "ssh") checkSelectedContent(sub)
    }

    private fun checkSelectedContent(parent: SiteRepo) {
        val path = "content/blog"
        val config = GitProcess.run(parent.dir, "cat-file", "blob", "main:.gitmodules") +
            "[submodule \"Blog\"]\n path = $path\n url = ../site.git\n branch = .\n".toByteArray()
        val previous = server.commitDirect("withsub", ".gitmodules", config)
        val old = server.git("site", "rev-parse", "main")
        val env = mapOf("GIT_INDEX_FILE" to tmp.root.resolve("pin-index").absolutePath)
        fun index(vararg args: String) = GitProcess.text(parent.dir, *args, env = env)
        index("read-tree", previous)
        index("update-index", "--add", "--cacheinfo", "160000,$old,$path")
        val base = index("commit-tree", index("write-tree"), "-p", previous, "-m", "Select blog")
        index("update-ref", "refs/heads/main", base, previous)

        val cache = tmp.newFolder()
        Publishers.open(cache, remote("withsub"), trustAll).use { parentGit ->
            assertEquals(base, parentGit.sync().tip)
            assertNull(parentGit.submodule(base, "content/blogs"))
            assertThrows(IllegalArgumentException::class.java) { parentGit.submodule(previous, path) }
            val mapping = parentGit.submodule(base, "$path/posts")!!
            assertEquals(remote().url, mapping.url)
            val bytes = post(57)
            val update = Publishers.open(tmp.newFolder(), remote(), trustAll).use { child ->
                val binding = mapping.bind(mapping.destination(), child.check())
                assertEquals(old, child.syncedTip())
                val write = change("Add a post", mapOf("new.md" to bytes)).copy(expectedTip = old)
                val childPlan = child.prepare(listOf(write), author) as Preparation.Ready
                val result = childPlan.commits.single()
                assertThrows(IllegalArgumentException::class.java) { child.confirmGitlink(binding, result.id) }
                assertEquals(result.id, (childPlan.push() as PublishResult.Done).tip)
                assertThrows(IllegalArgumentException::class.java) { parentGit.confirmGitlink(binding, base) }
                child.confirmGitlink(binding, result.id)
            }
            val pin = change("Update blog", emptyMap()).copy(expectedTip = base, gitlinks = listOf(update))
            fun plan(commit: Change) = parentGit.prepare(listOf(commit), author)
            for (file in listOf(path, "$path/new.md", "content", ".gitmodules")) {
                assertThrows(IllegalArgumentException::class.java) { plan(pin.copy(writes = mapOf(file to bytes))) }
                assertThrows(IllegalArgumentException::class.java) { plan(pin.copy(deletes = setOf(file))) }
            }
            assertThrows(IllegalArgumentException::class.java) { plan(pin.copy(gitlinks = listOf(update, update))) }
            assertThrows(IllegalArgumentException::class.java) { parentGit.publish(listOf(pin.copy(expectedTip = null)), author) }
            assertThrows(IllegalArgumentException::class.java) { parentGit.prepare(listOf(pin, pin), author) }
            val parentWrite = "public/extra.md"
            val mixed = plan(pin.copy(writes = mapOf(parentWrite to post(56)))) as Preparation.Ready
            assertEquals(setOf(parentWrite, path), mixed.commits.single().writes.map { it.path }.toSet())
            val pending = plan(pin) as Preparation.Ready
            val moved = server.commitDirect("withsub", "note.txt", post(24))
            assertEquals(PublishResult.Moved(moved), pending.push())
            assertEquals(PublishResult.Moved(moved), (plan(pin) as Preparation.Stopped).result)
            assertThrows(IllegalArgumentException::class.java) { plan(pin.copy(expectedTip = moved)) }

            val next = server.git("site", "rev-parse", "main")
            val fresh = parentGit.submodule(moved, path)!!
            val childCache = tmp.newFolder()
            val repin = Publishers.open(childCache, remote(), trustAll).use { child ->
                val checked = child.check()
                val binding = fresh.bind(fresh.destination(), checked)
                val target = remote()
                assertThrows(GitError.Unexpected::class.java) {
                    Publishers.localTree(childCache, target.url, target.branch, old)
                }
                child.cachePin(binding, GitTransfer())
                val pinned = Publishers.localTree(childCache, target.url, target.branch, old)
                assertFalse(pinned.entries.any { it.path == "new.md" })
                assertTrue(child.list().any { it.path == "new.md" })
                assertEquals(next, child.syncedTip())
                val parentRemote = remote("withsub")
                assertEquals(old, Publishers.localSubmodule(cache, parentRemote.url, parentRemote.branch, path)!!.pin)
                // A fresh depth-one fetch has no ancestry to walk. Only the actual parent in
                // the commit is evidence. A valid commit with another parent cannot be pinned.
                fun mapped(pinId: String, data: ByteArray): ChildDestination {
                    val link = TreeEntry(path, pinId, 0xe000)
                    val entry = TreeEntry(".gitmodules", Publishers.blobId(data), 0x81a4)
                    val other = selectedSubmodule(remote("withsub").url, "main", moved, path, listOf(entry, link)) { _, _ -> data }
                    return other!!.bind(binding.remote, checked)
                }
                assertThrows(IllegalArgumentException::class.java) { child.confirmGitlink(mapped(previous, config), next) }
                val wrongFile = child.confirmGitlink(mapped(old, config + "# changed".toByteArray()), next)
                val stale = plan(pin.copy(expectedTip = moved, gitlinks = listOf(wrongFile))) as Preparation.Stopped
                assertEquals(PublishResult.Stale(0, ".gitmodules", Publishers.blobId(config)), stale.result)
                child.confirmGitlink(binding, next)
            }
            val current = pin.copy(expectedTip = moved, gitlinks = listOf(repin))
            val ready = plan(current) as Preparation.Ready
            val expected = ready.commits.single()
            assertEquals(listOf(TreeEntry(path, next, 0xe000)), expected.writes)
            assertEquals(expected.id, (ready.push() as PublishResult.Done).tip)
            assertEquals(moved, index("rev-parse", "main^"))
            assertEquals(path, index("diff", "--name-only", moved, "main"))
            assertEquals("160000 commit $next\t$path", index("ls-tree", "main", path))
            assertArrayEquals(bytes, serverBlob("new.md"))
            for (dir in listOf(cache, parent.dir)) repo(dir).use {
                assertFalse(it.objectDatabase.has(ObjectId.fromString(next)))
                assertFalse(it.objectDatabase.has(ObjectId.fromString(Publishers.blobId(bytes))))
            }
        }
    }

    // Review Focus 2
    @Test fun rejectedPushIsRecoveredBySyncAndRebuild() {
        synced().use { p ->
            val other = server.commitDirect("site", "README.md", "changed elsewhere\n".toByteArray())
            val r = p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) as PublishResult.Done
            assertEquals(other, server.git("site", "rev-parse", "${r.tip}^"))
            assertEquals("changed elsewhere", server.git("site", "show", "main:README.md"))
            assertEquals(2, server.pushSessions); assertEquals(server.pushSessions, r.pushes)   // device check 11 relies on this equality
        }
    }

    // Review Focus 2
    @Test fun rejectedPushWithEditedExpectedFileReturnsStale() {
        once()
        val path = site.posts[0].path
        synced().use { p ->
            val tipOnServer = server.commitDirect("site", path, post(7))
            val r = p.publish(listOf(change("edit: Post 01", mapOf(path to post(8)), expect = mapOf(path to site.posts[0].blobId))), author)
            assertEquals(PublishResult.Stale(0, path, Publishers.blobId(post(7))), r)
            assertEquals(tipOnServer, server.git("site", "rev-parse", "main"))
        }
    }

    @Test fun expectMismatchReturnsStaleAndPushesNothing() {
        once()
        val before = server.reflogCount("site")
        val existing = site.posts[2].path
        val r = synced().use { it.publish(listOf(change("post: A", mapOf("src/content/post/a.md" to post(1))),
                                                 change("post: B", mapOf(existing to post(2)), expect = mapOf(existing to null))), author) }
        assertEquals(PublishResult.Stale(1, existing, site.posts[2].blobId), r)
        assertEquals(before, server.reflogCount("site")); assertEquals(0, server.pushSessions)
    }

    // Review Focus 1
    @Test fun identicalChangeIsDetectableAfterPush() {
        once()
        val img = image(2); val imgPath = "public/media/new/b.webp"; val md = post(3); val mdPath = "src/content/post/new-3.md"
        synced().use { it.publish(listOf(change("post: New 3", mapOf(mdPath to md, imgPath to img))), author) }
        synced().use { fresh ->                                                     // a new process: fresh directory, no memory of the push
            assertEquals(Publishers.blobId(img), fresh.list(imgPath).single().blobId)
            assertArrayEquals(md, fresh.read(mdPath))
            assertThrows(GitError.NotLocal::class.java) { fresh.read(imgPath) }
        }
        assertEquals(GitProcess.run(null, "hash-object", "--stdin", stdin = img).decodeToString().trim(), Publishers.blobId(img))
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", Publishers.blobId(ByteArray(0)))
    }

    @Test fun busyRemoteGivesUpAfterThreeRounds() {
        once()
        synced().use { p ->
            server.advanceBeforeEachPush = true
            val e = assertThrows(GitError.PushRefused::class.java) { p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) }
            assertEquals("the branch moved during each of 3 attempts", e.serverMessage)
            assertEquals(3, server.pushSessions)
            assertTrue(server.git("site", "log", "--format=%s", "main").lines().none { it == "post: New 1" })
        }
    }

    // Review finding 13: the branch moves after the advertisement, inside the server's ref update
    @Test fun branchMovingDuringThePushIsRecovered() {
        synced().use { p ->
            val moved = server.moveMainDuringNextPush("site", "README.md", "raced\n".toByteArray())
            val r = p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) as PublishResult.Done
            assertEquals(moved, server.git("site", "rev-parse", "${r.tip}^"))
            assertEquals("raced", server.git("site", "show", "main:README.md"))                   // the other writer's work survives
            assertEquals(2, server.pushSessions); assertEquals(server.pushSessions, r.pushes)
        }
    }

    @Test fun branchMovingDuringThePushOntoTheExpectedFileIsStale() {
        once()
        val path = site.posts[0].path
        synced().use { p ->
            val moved = server.moveMainDuringNextPush("site", path, post(7))
            val r = p.publish(listOf(change("edit: Post 01", mapOf(path to post(8)), expect = mapOf(path to site.posts[0].blobId))), author)
            assertEquals(PublishResult.Stale(0, path, Publishers.blobId(post(7))), r)
            assertEquals(moved, server.git("site", "rev-parse", "main")); assertEquals(1, server.pushSessions)
        }
    }

    @Test fun serverRefusalCarriesItsMessage() {
        val tip = server.git("site", "rev-parse", "main")
        val changes = listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1))))
        synced().use { publisher ->
            fun refuse(message: String): String {
                server.rejectPushesWithHook("site", message)
                val error = assertThrows(GitError.PushRefused::class.java) { publisher.publish(changes, author) }
                assertEquals(tip, server.git("site", "rev-parse", "main"))
                return error.serverMessage
            }
            assertEquals("deploy frozen", refuse("deploy frozen"))
            val long = "deploy frozen\n" + "x".repeat(100_000)
            server.httpPushReply = GitTestServer.PushReply.GZIP
            val kept = refuse(long)
            assertEquals(8192, kept.length)
            assertEquals(long.take(kept.length), kept)
            assertEquals(2, server.pushSessions)

            // After the hook is removed, an explicit retry must still publish just once.
            check(site.dir.resolve("hooks/pre-receive").delete())
            if (transport == "http") {
                server.httpPushReply = GitTestServer.PushReply.INTERRUPTED
                assertThrows(GitError.Unexpected::class.java) { publisher.publish(changes, author) }
                assertEquals(tip, publisher.syncedTip())
                assertEquals(tip, server.git("site", "rev-parse", "main^"))
                server.httpPushReply = GitTestServer.PushReply.NORMAL
            }
            val sent = publisher.publish(changes, author) as PublishResult.Done
            assertEquals(sent.tip, server.git("site", "rev-parse", "main"))
            assertEquals(tip, server.git("site", "rev-parse", "main^"))
            assertEquals(if (transport == "http") 4 else 3, server.pushSessions)
        }
    }

    // Review 2 finding 15: a refusal stays a refusal when another writer also moved the branch
    @Test fun refusalDuringAConcurrentMoveIsNotRetried() {
        synced().use { p ->
            val moved = server.moveMainDuringNextPush("site", "README.md", "raced\n".toByteArray(), rejectWith = "deploy frozen")
            val e = assertThrows(GitError.PushRefused::class.java) { p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) }
            assertEquals("deploy frozen", e.serverMessage)
            assertEquals(1, server.pushSessions); assertEquals(moved, server.git("site", "rev-parse", "main"))
        }
    }

    // Review 2 finding 6: a file and a directory or gitlink never replace each other, also on a raced base
    @Test fun pathConflictsAreStaleAndTouchNothing() {
        once()
        synced().use { p ->
            server.commitDirect("site", "notes", "a file\n".toByteArray())                          // another writer puts a file where our directory goes
            val ls1 = server.git("site", "ls-tree", "-r", "-t", "main")
            assertEquals(PublishResult.Stale(0, "notes", Publishers.blobId("a file\n".toByteArray())),
                p.publish(listOf(change("post: N", mapOf("notes/new.md" to post(1)), expect = mapOf("notes/new.md" to null))), author))
            assertEquals(ls1, server.git("site", "ls-tree", "-r", "-t", "main"))
            server.commitDirect("site", "drafts/x.md", "x\n".toByteArray())                         // and a directory where our file goes
            val ls2 = server.git("site", "ls-tree", "-r", "-t", "main")
            assertEquals(PublishResult.Stale(0, "drafts", server.git("site", "rev-parse", "main:drafts")),
                p.publish(listOf(change("post: D", mapOf("drafts" to post(2)), expect = mapOf("drafts" to null))), author))
            assertEquals(ls2, server.git("site", "ls-tree", "-r", "-t", "main"))
            assertEquals(2, server.pushSessions)                                                     // one rejected push each, nothing pushed after the conflict
        }
    }

    // Review finding 12: recovery on a server without filter keeps the caller's consent, and only for that remote
    @Test fun rejectedPushOnServerWithoutFilterUsesTheStoredChoice() {
        once()
        val nf = SiteRepoBuilder.build(server.root, "nofilter", allowFilter = false)
        Publishers.open(tmp.newFolder(), remote("nofilter"), trustAll).use { p ->
            p.sync(allowFullTip = true)
            val other = server.commitDirect("nofilter", "README.md", "changed elsewhere\n".toByteArray())
            val r = p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) as PublishResult.Done
            assertEquals(other, server.git("nofilter", "rev-parse", "${r.tip}^"))
            assertEquals(2, server.pushSessions); assertEquals(server.pushSessions, r.pushes)
            assertArrayEquals(nf.images[0].content, p.read(nf.images[0].path))
        }
    }

    // Contract addition 9 (a directory is never switched to another remote, Contract addition 6, so this is the only state without a base)
    @Test fun publishBeforeTheFirstSyncThrows() {
        once()
        Publishers.open(tmp.newFolder(), remote(), trustAll).use { p ->
            assertThrows(IllegalStateException::class.java) { p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) }
        }
        assertEquals(0, server.pushSessions)
    }

    // Decision 15: the sender compares a queued post's branch with the branch this repository really syncs
    @Test fun syncedBranchIsTheStoredBranch() {
        once()
        val dir = tmp.newFolder()
        Publishers.open(dir, remote(), trustAll).use { p ->
            assertNull(p.syncedBranch())
            p.sync()
            assertEquals("main", p.syncedBranch())
            server.git("site", "symbolic-ref", "HEAD", "refs/heads/preview")
            p.sync()
            assertEquals("main", p.syncedBranch())
        }
        Publishers.open(dir, remote(), trustAll).use { assertEquals("main", it.syncedBranch()) }
    }

    // The sender marks an attempt with the commit the publisher will really build on
    @Test fun syncedTipIsTheLocalTip() {
        once()
        Publishers.open(tmp.newFolder(), remote(), trustAll).use { p ->
            assertNull(p.syncedTip())
            val synced = p.sync()
            assertEquals(synced.tip, p.syncedTip())
            val done = p.publish(listOf(change("post: New 1", mapOf("src/content/post/new-1.md" to post(1)))), author) as PublishResult.Done
            assertEquals(done.tip, p.syncedTip())
            val moved = server.commitDirect("site", "README.md", "moved by another writer\n".toByteArray())
            assertEquals(done.tip, p.syncedTip())                                                  // a read, no network
            p.check()
            assertEquals(moved, p.syncedTip())
        }
    }

    @Test fun gcNeverRunsAndNewObjectsStayLoose() {
        once()
        val dir = tmp.newFolder(); val img = image(3)
        synced(dir).use { it.publish(listOf(change("post: New 1", mapOf("public/media/new/c.webp" to img))), author) }
        val id = Publishers.blobId(img)
        assertTrue(File(dir, "objects/${id.take(2)}/${id.drop(2)}").isFile)
        repo(dir).use {
            assertEquals(0, it.config.getInt("gc", "auto", -1))
            assertFalse(it.config.getBoolean("fetch", "autogc", true))
            assertEquals("photos stay out of the delta search of a push", 200 * 1024, PackConfig(it).bigFileThreshold)
        }
    }

    // Review finding 11: past JGit's default pack threshold (gc.autoPackLimit 50) on the main and the side repository
    @Test fun manyFetchesNeverRepackOrPrune() {
        once()
        val dir = tmp.newFolder()
        synced(dir).use { p ->
            p.publish(listOf(change("post: New 1", mapOf("public/media/new/d.webp" to image(4)))), author)
            val loose = looseObjects(dir)                                 // a prune would remove these
            // Git repacks above 50 packs. Copies under other names count like those of many real fetches.
            val first = packNames(dir).first().removeSuffix(".pack")
            repeat(53) { n ->
                for (type in listOf("pack", "idx")) File(dir, "objects/pack/$first.$type").copyTo(File(dir, "objects/pack/pack-%040x.$type".format(n)))
            }
            server.commitDirect("site", "notes/n.md", "n\n".toByteArray()); p.sync()
            val packsBefore = packNames(dir)
            assertTrue(packsBefore.size.toString(), packsBefore.size > 52)
            assertArrayEquals(site.images[0].content, p.fetch(listOf(site.images[0].path))[site.images[0].path])   // side repository fetch
            assertTrue(packNames(dir).containsAll(packsBefore)); assertEquals(packsBefore.size + 1, packNames(dir).size)
            assertTrue(looseObjects(dir).containsAll(loose))
            assertFalse(File(dir, "gc.pid").exists()); assertFalse(File(dir, "gc.log").exists())
            site.posts.forEach { assertArrayEquals(it.path, it.content, p.read(it.path)) }
            assertArrayEquals("n\n".toByteArray(), p.read("notes/n.md"))
        }
    }
}
