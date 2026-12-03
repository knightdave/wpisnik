package pl.rycerz.wpisnik.devicetest

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.Random
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.SshKeys

object DeviceChecks {
    const val RUN_TOTAL = 17
    val RUN_NAMES: List<String> = listOf("key-after-restart", "ssh-check", "ssh-sync", "ssh-hostkey-mismatch", "http-sync", "http-wrong-password", "http-no-filter", "front-matter", "image-by-id", "ssh-publish", "push-rejected-recovered", "second-fetch", "http-publish", "stale", "home-isolated", "passphrase-import", "no-non-sdk-api")

    /** Runs checks 2 to 16 under [work]; the caller owns checks 1 and 17 and the DONE record. */
    fun runShared(log: CheckLog, config: GateConfig, privateKey: ByteArray, work: File) {
        config.caPem?.let(Tls::useOnly)
        SharedRun(config, privateKey, work).run(log)
    }

    private class SharedRun(val config: GateConfig, val privateKey: ByteArray, val work: File) {
        fun run(log: CheckLog) {
            fun record(n: Int, block: () -> String) = log.check(n, RUN_NAMES[n - 1], block)
            record(2, ::check2)
            record(3, ::check3)
            record(4, ::check4)
            record(5, ::check5)
            record(6, ::check6)
            record(7, ::check7)
            record(8, ::check8)
            record(9, ::check9)
            record(10, ::check10)
            Race().use { race ->
                record(11) { check11(race) }
                record(12) { check12(race) }
            }
            record(13, ::check13)
            record(14, ::check14)
            record(15, ::check15)
            record(16, ::check16)
        }

        private fun check2(): String {
            val offered = AtomicReference<String>()
            return ssh(dir(2), saw = offered::set).use { pub ->
                val result = try {
                    pub.check()
                } catch (rejected: GitError.HostKeyRejected) {
                    throw IllegalStateException("offered ${rejected.offer.fingerprint}, expected ${config.hostFingerprint}", rejected)
                }
                val fingerprint = offered.get()
                seen(fingerprint == config.hostFingerprint && result.canPush && result.filterSupported && result.headBranch == "main") {
                    "offered $fingerprint, expected ${config.hostFingerprint}; check returned $result"
                }
                "offered $fingerprint, writable filtered main"
            }
        }

        private fun check3() = ssh(dir(3)).use { pub ->
            val sync = pub.sync()
            seen(sync.filtered) { "sync returned $sync" }
            depthOne(dir(3), sync.tip)
            val image = images(pub).firstOrNull() ?: error("no image in the synced tree")
            expect<GitError.NotLocal> { pub.read(image) }
            "filtered tip ${sync.tip}, one shallow boundary and image not local"
        }

        private fun check4() = ssh(dir(4), fingerprint = "SHA256:" + "A".repeat(43)).use { pub ->
            val rejected = expect<GitError.HostKeyRejected> { pub.sync() }
            seen(rejected.offer.fingerprint == config.hostFingerprint) {
                "mismatch offered ${rejected.offer.fingerprint}, expected ${config.hostFingerprint}"
            }
            val entries = pub.list()
            seen(entries.isEmpty()) { "rejected sync left ${entries.size} entries" }
            "rejected ${rejected.offer.fingerprint}, tree still empty"
        }

        private fun check5(): String {
            val dir = dir(5)
            val tls = config.caPem?.let { ca ->
                try {
                    Tls.useOnly(checkNotNull(config.otherCaPem) { "missing unrelated TLS CA" })
                    http(dir).use { pub ->
                        val failure = expect<GitError> { pub.check() }
                        if (failure is GitError.AuthRefused || failure.gateCauses().none { it is SSLException }) {
                            throw IllegalStateException("wrong CA did not fail in TLS", failure)
                        }
                    }
                } finally {
                    Tls.useOnly(ca)
                }
                "tls-negative: rejected"
            } ?: "tls-negative: skipped (plain http)"
            return http(dir).use { pub ->
                val result = pub.check()
                seen(result.canPush && result.filterSupported) { "check returned $result" }
                val sync = pub.sync()
                seen(sync.filtered) { "sync returned $sync" }
                depthOne(dir, sync.tip)
                val firstPost = "${POST_DIR}post-01.md"
                title(frontMatter(pub, firstPost), "01", firstPost)
                val paths = images(pub)
                seen(paths.size == 3 && paths.toSet().size == 3) { "expected three distinct fixture images, saw $paths" }
                for (path in paths) {
                    val hash = path.substringAfterLast('/').removeSuffix(".webp")
                    seen(hash.length == 64 && hash.all { it in HEX } && path == mediaPath(hash)) {
                        "unexpected fixture image path $path"
                    }
                }
                paths.forEach { path -> expect<GitError.NotLocal> { pub.read(path) } }
                "$tls; writable filtered tip ${sync.tip}, ${paths.size} images not local"
            }
        }

        private fun check6() = http(dir(6), password = "wrong").use { pub ->
            expect<GitError.AuthRefused> { pub.sync() }
            "wrong password refused"
        }

        private fun check7() = http(dir(7), url = config.noFilterUrl).use { pub ->
            expect<GitError.NoFilter> { pub.sync() }
            "server without filter refused"
        }

        private fun check8() = ssh(dir(8)).use { pub ->
            pub.sync()
            seen(config.posts > 0) { "invalid post count ${config.posts}" }
            val numbers = (1..config.posts).map { it.toString().padStart(2, '0') }
            val expected = numbers.map { "${POST_DIR}post-$it.md" }
            val actual = pub.list(POST_DIR).map { it.path }.sorted()
            seen(actual == expected.sorted()) { "expected ${expected.size} post paths, saw $actual" }
            for ((number, path) in numbers.zip(expected)) {
                val lines = frontMatter(pub, path)
                title(lines, number, path)
                val date = "publishDate: 2026-01-${number}T10:00:00Z"
                seen(date in lines) { "$path expected $date, saw ${lines.filter { it.startsWith("publishDate:") }}" }
            }
            "${expected.size} post paths with matching titles and dates"
        }

        private fun check9() = ssh(dir(9)).use { pub ->
            pub.sync()
            val paths = images(pub)
            seen(paths.size >= 2) { "expected at least two images, saw ${paths.size}" }
            val (chosen, second) = paths
            expect<GitError.NotLocal> { pub.read(chosen) }
            expect<GitError.NotLocal> { pub.read(second) }
            val fetched = pub.fetch(listOf(chosen))
            seen(fetched.keys == setOf(chosen)) { "fetch of $chosen returned ${fetched.keys}" }
            val bytes = fetched.getValue(chosen)
            val sha = bytes.sha256Hex()
            seen(sha == chosen.substringAfterLast('/').removeSuffix(".webp")) { "$chosen fetched SHA-256 $sha" }
            seen(bytes.contentEquals(pub.read(chosen))) { "cached content differs for $chosen" }
            expect<GitError.NotLocal> { pub.read(second) }
            "fetched and cached $sha, second image still not local"
        }

        private fun check10(): String {
            val postPath = "${POST_DIR}gate-10.md"
            val post = markdown("Gate SSH publish")
            val image = ByteArray(300_000).also(Random(10)::nextBytes)
            val sha = image.sha256Hex()
            val imagePath = mediaPath(sha)
            val written = ssh(dir(10)).use { pub ->
                pub.sync()
                done(pub.publish(listOf(add("Gate SSH publish", mapOf(postPath to post, imagePath to image))), AUTHOR))
            }
            seen(written.commits.size == 1) { "publish returned ${written.commits.size} commits" }
            ssh(File(work, "10-verify")).use { pub ->
                pub.sync()
                val imageIds = entryIds(pub, imagePath)
                val expected = Publishers.blobId(image)
                seen(imageIds == listOf(expected)) { "$imagePath expected blob $expected, saw $imageIds" }
                seen(post.contentEquals(pub.read(postPath))) { "$postPath was missing or differed from the published bytes" }
            }
            return "published one commit with the image and post at ${written.tip}"
        }

        private fun check11(race: Race): String {
            val a = ssh(File(work, "11-a")).also { race.a = it }
            val b = ssh(File(work, "11-b")).also { race.b = it }
            a.sync()
            b.sync()
            val first = done(b.publish(listOf(add("Gate writer B", mapOf(FB to markdown("Gate writer B")))), AUTHOR))
            // A must publish from its original base without another sync by this caller.
            val second = done(a.publish(listOf(add("Gate writer A", mapOf(FA to markdown("Gate writer A")))), AUTHOR))
            race.recoveredTip = second.tip
            seen(second.tip != first.tip && second.pushes == 2) {
                "B returned ${first.tip}, A returned ${second.tip} with pushes=${second.pushes}"
            }
            seen(entryIds(a, FB).size == 1) { "A's recovered tree does not contain $FB" }
            ssh(dir(11)).use { pub ->
                val sync = pub.sync()
                val hasA = entryIds(pub, FA).size == 1
                val hasB = entryIds(pub, FB).size == 1
                seen(sync.tip == second.tip && hasA && hasB) {
                    "fresh sync returned ${sync.tip}, expected ${second.tip}; A path present=$hasA, B path present=$hasB"
                }
            }
            return "recovered from ${first.tip} to ${second.tip}; pushes=${second.pushes}"
        }

        private fun check12(race: Race): String {
            val tip = checkNotNull(race.recoveredTip) { "needs check 11" }
            val b = checkNotNull(race.b) { "needs check 11" }
            seen(entryIds(b, FA).isEmpty()) { "B already lists $FA before the second fetch" }
            val sync = b.sync()
            seen(sync.tip == tip && sync.filtered) { "B returned $sync, expected filtered tip $tip" }
            seen(entryIds(b, FA).size == 1) { "B does not list $FA after the second fetch" }
            val boundaries = File(work, "11-b/shallow").readLines()
            seen(boundaries.size > 1) { "B has ${boundaries.size} shallow boundaries after the second fetch" }
            return "fetched $tip with ${boundaries.size} shallow boundaries"
        }

        private fun check13() = http(dir(13)).use { pub ->
            pub.sync()
            val writes = mapOf("${POST_DIR}gate-13.md" to markdown("Gate HTTP publish"))
            val result = done(pub.publish(listOf(add("Gate HTTP publish", writes)), AUTHOR))
            "published through HTTP transport at ${result.tip}"
        }

        private fun check14(): String {
            val path = "${POST_DIR}post-01.md"
            val before = ssh(dir(14)).use { pub ->
                val tip = pub.sync().tip
                val actual = entryIds(pub, path).single()
                val change = Change("edit: Post 01", mapOf(path to markdown("Gate stale")), emptySet(), mapOf(path to "0".repeat(40)), TIME)
                val result = pub.publish(listOf(change), AUTHOR)
                seen(result == PublishResult.Stale(0, path, actual)) { "wrong expect for $path returned $result" }
                tip
            }
            ssh(File(work, "14-verify")).use { pub ->
                val after = pub.sync().tip
                seen(before == after) { "wrong expect changed the tip from $before to $after" }
            }
            return "wrong expect refused, tip still $before"
        }

        private fun check15(): String {
            val home = File(checkNotNull(System.getProperty("user.home")) { "user.home is not set" }).canonicalFile
            val files = checkNotNull(work.absoluteFile.parentFile).canonicalFile
            seen(home != files && home.toPath().startsWith(files.toPath())) { "user.home $home is not inside $files" }
            val checkDirs = checkNotNull(work.listFiles()) { "cannot list check directories in $work" }.filter(File::isDirectory)
            for (candidate in listOf(home) + checkDirs.map { File(it, "home") }) {
                for (name in listOf(".config", ".gitconfig")) {
                    val entry = candidate.resolve(name).toPath()
                    seen(Files.notExists(entry, NOFOLLOW_LINKS)) { "config entry present or inaccessible: $entry" }
                }
            }
            return "no config in user.home or check homes"
        }

        private fun check16(): String {
            val key = config.passphraseKey
            val missing = SshKeys.import(key, null)
            seen(missing == SshKeys.Imported.NeedsPassphrase) { "missing passphrase returned $missing" }
            val empty = SshKeys.import(key, charArrayOf())
            seen(empty == SshKeys.Imported.NeedsPassphrase) { "empty passphrase returned $empty" }
            val wrong = SshKeys.import(key, "wrong".toCharArray())
            seen(wrong == SshKeys.Imported.WrongPassphrase) { "wrong passphrase returned $wrong" }
            val result = SshKeys.import(key, "right horse".toCharArray())
            val imported = result as? SshKeys.Imported.Ok ?: error("correct passphrase returned $result")
            seen(imported.publicLine == config.passphraseKeyPublic) { "imported key does not match the authorized public key" }
            return ssh(dir(16), key = imported.privateKey).use { pub ->
                "imported key synced ${pub.sync().tip} without passphrase"
            }
        }

        private fun dir(number: Int) = File(work, number.toString())

        private fun ssh(
            dir: File, key: ByteArray = privateKey, fingerprint: String = config.hostFingerprint, saw: (String) -> Unit = {},
        ): Publisher = Publishers.open(dir, RemoteSpec(config.sshUrl, null, Auth.SshKey(key))) { offer ->
            saw(offer.fingerprint)
            offer.fingerprint == fingerprint
        }

        private fun http(dir: File, url: String = config.httpUrl, password: String = config.httpPassword): Publisher =
            Publishers.open(dir, RemoteSpec(url, null, Auth.Password(config.httpUser, password.toCharArray()))) {
                it.fingerprint == config.hostFingerprint
            }
    }

    private class Race : AutoCloseable {
        var a: Publisher? = null
        var b: Publisher? = null
        var recoveredTip: String? = null

        override fun close() {
            try {
                b?.close()
            } finally {
                a?.close()
            }
        }
    }

    private inline fun seen(condition: Boolean, detail: () -> String) {
        if (!condition) throw IllegalStateException(detail())
    }

    private inline fun <reified E : GitError> expect(action: () -> Unit): E {
        try {
            action()
        } catch (e: GitError) {
            if (e is E) return e
            throw IllegalStateException("expected ${E::class.java.name}, saw ${e.javaClass.name}", e)
        }
        error("expected ${E::class.java.name}, operation succeeded")
    }

    private fun depthOne(dir: File, tip: String) {
        val lines = File(dir, "shallow").readLines()
        seen(lines == listOf(tip)) { "expected one shallow boundary at $tip, saw $lines" }
    }

    private fun mediaPath(sha: String) =
        "$MEDIA_DIR${sha.take(2)}/${sha.substring(2, 4)}/${sha.substring(4, 6)}/$sha.webp"

    private fun images(pub: Publisher): List<String> =
        pub.list(MEDIA_DIR).map { it.path }.filter { it.endsWith(".webp") }.sorted()

    private fun entryIds(pub: Publisher, path: String): List<String> =
        pub.list(path).filter { it.path == path }.map { it.blobId }

    private fun frontMatter(pub: Publisher, path: String): List<String> {
        val text = checkNotNull(pub.read(path)) { "$path is missing" }.decodeToString()
        seen(text.startsWith("---\n")) { "$path has no opening front matter delimiter" }
        val end = text.indexOf("\n---\n", startIndex = 3)
        seen(end >= 0) { "$path has no closing front matter delimiter" }
        if (end == 3) return emptyList()
        return text.substring(4, end).split('\n')
    }

    private fun title(lines: List<String>, number: String, path: String) {
        val expected = "title: \"Post $number\""
        seen(expected in lines) { "$path expected $expected, saw ${lines.filter { it.startsWith("title:") }}" }
    }

    private fun ByteArray.sha256Hex(): String = buildString(64) {
        for (byte in MessageDigest.getInstance("SHA-256").digest(this@sha256Hex)) {
            val n = byte.toInt() and 0xff
            append(HEX[n shr 4])
            append(HEX[n and 0xf])
        }
    }

    private fun markdown(title: String) = "---\ntitle: \"$title\"\n---\n\nSynthetic device gate post.\n".toByteArray()

    private fun add(title: String, writes: Map<String, ByteArray>) =
        Change("post: $title", writes, emptySet(), writes.keys.associateWith { null }, TIME)

    private fun done(result: PublishResult): PublishResult.Done =
        result as? PublishResult.Done ?: error("expected a completed publish, saw $result")

    private const val POST_DIR = "src/content/post/"
    private const val MEDIA_DIR = "public/media/"
    private const val FA = "${POST_DIR}gate-11-a.md"
    private const val FB = "${POST_DIR}gate-11-b.md"
    private const val HEX = "0123456789abcdef"
    private val AUTHOR = Identity("Device gate", "gate@example.invalid")
    private val TIME = OffsetDateTime.parse("2026-02-01T10:00:00Z")
}
