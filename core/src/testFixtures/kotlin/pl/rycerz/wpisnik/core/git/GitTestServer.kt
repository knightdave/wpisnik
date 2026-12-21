package pl.rycerz.wpisnik.core.git

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.security.PublicKey
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.apache.sshd.common.AttributeRepository.AttributeKey
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.forward.RejectAllForwardingFilter

/**
 * Loopback Git endpoints. The root and the configs and hooks inside it belong to the test.
 * HTTP POST bodies are capped at 32 MiB both before and after upload-pack gzip decoding (413).
 * Unexpected fixture failures are reported by [close], even after headers were sent.
 */
class GitTestServer @JvmOverloads constructor(
    val root: File,
    private val httpBackendCommand: List<String> = listOf("git", "http-backend"),
) : AutoCloseable {
    companion object {
        const val WRITER = "writer"
        const val WRITER_PASSWORD = "s3cret-w"
        const val READER = "reader"
        const val READER_PASSWORD = "s3cret-r"

        fun lockedClientKey(passphrase: String): ByteArray {
            val pair = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
            val protection = OpenSSHKeyEncryptionContext().apply {
                cipherType = "256"
                password = passphrase
                kdfRounds = 4
            }
            val out = ByteArrayOutputStream()
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(pair, "", protection, out)
            return out.toByteArray()
        }
    }

    enum class ReceiveFault {
        HANG_UP, GARBAGE, SERVER_ERROR, ERR_LINE, TRUNCATED, FIRST_FLUSH, BAD_SENTINEL, BAD_NAME, DENIAL_TEXT, NOT_SMART,
    }

    @Volatile var advanceBeforeEachPush = false
    @Volatile var receiveFault: ReceiveFault? = null
    enum class PushReply { NORMAL, GZIP, INTERRUPTED }
    @Volatile var httpPushReply = PushReply.NORMAL

    private val realRoot = Files.createDirectories(root.toPath()).toRealPath()
    private val keys = AttributeKey<Access>()
    @Volatile private var authorized: List<Pair<PublicKey, Access>> = emptyList()
    private val receivedUploads = ConcurrentLinkedQueue<String>()
    private val sessions = AtomicInteger()
    private val sent = AtomicLong()
    val uploadPackBodies: List<String> get() = receivedUploads.toList()
    val pushSessions: Int get() = sessions.get()
    val responseBytes: Long get() = sent.get()
    @Volatile var afterResponseWrite: ((Long) -> Unit)? = null

    private val hostKey = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
    val hostKeyFingerprint: String = KeyUtils.getFingerPrint(BuiltinDigests.sha256, hostKey.public)
    private val workers = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("fixture-server-", 0).factory())
    private val deadlines = ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name("fixture-deadline").factory()).apply {
        removeOnCancelPolicy = true
    }
    private val stopped = AtomicBoolean()
    private val running = ConcurrentHashMap.newKeySet<FixtureProcess>()
    private val fixtureFailures = ConcurrentLinkedQueue<Exception>()
    private val processLock = Any()
    private val updateLock = Any()

    private val ssh = SshServer.setUpDefaultServer()
    private val http: HttpServer
    val httpPort: Int get() = http.address.port
    val sshPort: Int get() = ssh.port

    init {
        var boundHttp: HttpServer? = null
        try {
            ssh.apply {
                host = LOOPBACK
                port = 0
                keyPairProvider = KeyPairProvider.wrap(hostKey)
                userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
                passwordAuthenticator = null
                keyboardInteractiveAuthenticator = null
                shellFactory = null
                forwardingFilter = RejectAllForwardingFilter.INSTANCE
                CoreModuleProperties.NIO_WORKERS.set(this, 2)
                CoreModuleProperties.WINDOW_TIMEOUT.set(this, Duration.ofSeconds(5))
                CoreModuleProperties.STOP_WAIT_TIME.set(this, Duration.ofSeconds(5))
                publickeyAuthenticator = { user, key, session ->
                    val access = authorized.firstOrNull { (allowed, _) -> KeyUtils.compareKeys(allowed, key) }?.second
                    if (user == "git" && access != null) {
                        session.setAttribute(keys, access)
                        true
                    } else false
                }
                commandFactory = { _, command -> GitCommand(command) }
                start()
            }
            boundHttp = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0)
            http = boundHttp.apply {
                executor = workers
                createContext("/", ::handleHttp)
                start()
            }
        } catch (e: Exception) {
            try {
                boundHttp?.stop(0)
            } finally {
                stopWorkersAndSsh()
            }
            throw e
        }
    }

    fun httpUrl(repo: String): String = "http://$LOOPBACK:$httpPort/${fixtureRepoName(repo)}.git"
    fun sshUrl(repo: String): String = "ssh://git@$LOOPBACK:$sshPort/${fixtureRepoName(repo)}.git"

    @Synchronized fun authorize(publicLine: String, readOnly: Boolean = false) {
        val key = PublicKeyEntry.parsePublicKeyEntry(publicLine).resolvePublicKey(null, null, null)
        authorized = authorized.filterNot { KeyUtils.compareKeys(it.first, key) } +
            (key to if (readOnly) Access.READ else Access.WRITE)
    }

    fun git(repo: String, vararg args: String): String = GitProcess.text(requireRepo(repo), *args)

    fun reflogCount(repo: String): Int = git(repo, "reflog", "show", "--format=%H", MAIN)
        .lineSequence().count { it.isNotBlank() }

    fun commitDirect(repo: String, path: String, content: ByteArray): String = synchronized(updateLock) {
        prepareCommit(requireRepo(repo), path, content, updateMain = true).second
    }

    fun moveMainDuringNextPush(repo: String, path: String, content: ByteArray, rejectWith: String? = null): String =
        synchronized(updateLock) {
            val dir = requireRepo(repo)
            val (old, next) = prepareCommit(dir, path, content)
            writeHook(dir) { hook ->
                // Removing this installation's empty token directory is an atomic claim.
                // Leave the spent hook inert so a late caller cannot unlink its replacement.
                val token = Files.createTempDirectory(hook.parentFile.toPath(), ".race-")
                "rmdir -- ${shellLiteral(token.toString())} 2>/dev/null || exit 0\n" +
                    // The race uses a commit already in this bare repo, not objects from the incoming push.
                    "env -u GIT_QUARANTINE_PATH -u GIT_OBJECT_DIRECTORY -u GIT_ALTERNATE_OBJECT_DIRECTORIES " +
                    "git --git-dir=${shellLiteral(dir.path)} update-ref -m race $MAIN $next $old || exit 1\n" +
                    if (rejectWith == null) "exit 0\n" else hookRejection(rejectWith)
            }
            next
        }

    fun rejectPushesWithHook(repo: String, message: String) = synchronized(updateLock) {
        writeHook(requireRepo(repo)) { hookRejection(message) }
    }

    @Synchronized override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        try {
            http.stop(0)
        } finally {
            stopWorkersAndSsh()
        }
        val first = fixtureFailures.poll() ?: return
        throw IOException("GitTestServer fixture failed", first).apply { fixtureFailures.forEach(::addSuppressed) }
    }

    private fun stopWorkersAndSsh() {
        stopped.set(true)
        // toTypedArray, not toList: a process that ends removes itself without the lock, and toList on a set of one
        // calls next() on an iterator that may by then be empty.
        val active = synchronized(processLock) { running.toTypedArray().toList() }
        active.forEach { it.cancel() }
        deadlines.shutdownNow()
        try {
            ssh.stop(true)
        } finally {
            workers.shutdownNow()
            val failures = active.mapNotNull { runCatching { it.close() }.exceptionOrNull() }
            awaitFixtureCleanup("server workers") { workers.awaitTermination(it, NANOSECONDS) }
            if (failures.isNotEmpty()) throw IOException("Could not clean up GitTestServer processes", failures.first()).apply {
                failures.drop(1).forEach(::addSuppressed)
            }
        }
    }

    private fun repoDir(name: String): File? {
        val path = realRoot.resolve("${fixtureRepoName(name)}.git")
        // Only a direct child with a bare repo layout, never a symlink or a worktree.
        if (!Files.isDirectory(path, NOFOLLOW_LINKS) ||
            !Files.isRegularFile(path.resolve("HEAD"), NOFOLLOW_LINKS) ||
            !Files.isRegularFile(path.resolve("config"), NOFOLLOW_LINKS) ||
            !Files.isDirectory(path.resolve("objects"), NOFOLLOW_LINKS) ||
            !Files.isDirectory(path.resolve("refs"), NOFOLLOW_LINKS)
        ) return null
        return path.toFile()
    }

    private fun requireRepo(name: String): File = requireNotNull(repoDir(name)) { "Missing fixture repository" }

    private fun prepareCommit(dir: File, path: String, content: ByteArray, updateMain: Boolean = false): Pair<String, String> {
        require(path.split('/').all { it.isNotEmpty() && it != "." && it != ".." && !it.equals(".git", ignoreCase = true) } &&
            path.none { it == '\\' || it.isISOControl() }) { "Invalid fixture tree path" }
        val indexDir = Files.createTempDirectory("wpisnik-index-").toFile()
        try {
            val env = mapOf("GIT_INDEX_FILE" to indexDir.resolve("index").path)
            val old = GitProcess.text(dir, "rev-parse", "--verify", MAIN, env = env)
            val blob = GitProcess.run(dir, "hash-object", "-w", "--stdin", stdin = content, env = env).decodeToString().trim()
            GitProcess.run(dir, "read-tree", old, env = env)
            GitProcess.run(dir, "update-index", "--add", "--cacheinfo", "100644,$blob,$path", env = env)
            val tree = GitProcess.text(dir, "write-tree", env = env)
            val next = GitProcess.text(dir, "-c", "commit.gpgsign=false", "commit-tree", tree, "-p", old, "-m", "Direct fixture update", env = env)
            // These are also shell literals in the test hook, so accept only full object ids.
            check(OID.matches(old) && OID.matches(next))
            if (updateMain) GitProcess.run(dir, "update-ref", "-m", "direct", MAIN, next, old, env = env)
            return old to next
        } finally {
            check(indexDir.deleteRecursively()) { "Could not remove temporary fixture index" }
        }
    }

    private fun writeHook(dir: File, body: (File) -> String) {
        val hooks = dir.resolve("hooks").toPath()
        if (Files.notExists(hooks, NOFOLLOW_LINKS)) Files.createDirectory(hooks)
        require(Files.isDirectory(hooks, NOFOLLOW_LINKS)) { "Invalid fixture hooks directory" }
        val hook = hooks.resolve("pre-receive")
        val temp = Files.createTempFile(hooks, ".fixture-", ".hook")
        try {
            Files.writeString(temp, "#!/bin/sh\n" + body(hook.toFile()))
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.move(temp, hook, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun handleHttp(exchange: HttpExchange) {
        exchange.use {
            try {
                val user = authenticate(exchange.requestHeaders.getFirst("Authorization"))
                if (user == null) {
                    exchange.responseHeaders.add("WWW-Authenticate", "Negotiate")
                    exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"git\"")
                    return reply(exchange, 401)
                }
                val uri = exchange.requestURI
                val route = HTTP_PATH.matchEntire(uri.rawPath) ?: return reply(exchange, 404)
                val (name, endpoint) = route.destructured
                val advert = exchange.requestMethod == "GET" && endpoint == "info/refs"
                val service = when {
                    advert -> when (uri.rawQuery) {
                        "service=git-upload-pack" -> UPLOAD
                        "service=git-receive-pack" -> RECEIVE
                        else -> return reply(exchange, 404)
                    }
                    exchange.requestMethod == "POST" && uri.rawQuery == null && (endpoint == UPLOAD || endpoint == RECEIVE) -> endpoint
                    else -> return reply(exchange, 404)
                }
                if (".." in name) return reply(exchange, 404)
                val attempt = if (advert && service == RECEIVE) sessions.incrementAndGet() else null
                if (service == RECEIVE && user == READER) return reply(exchange, 403)
                val dir = repoDir(name) ?: return reply(exchange, 404)
                val deadline = System.nanoTime() + SECONDS.toNanos(HTTP_BACKEND_SECONDS)
                if (attempt != null) {
                    val fault = receiveFault
                    GitProcess.withRequestDeadline(deadline) {
                        advanceIfRequested(name, attempt)
                        if (fault != null) faultHttp(exchange, fault, name, dir)
                    }
                    if (fault != null) return
                }
                val encoding = exchange.requestHeaders.getFirst("Content-Encoding").orEmpty()
                if (!advert && (exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull() ?: 0) > REQUEST_LIMIT) {
                    return reply(exchange, 413)
                }
                val body = try {
                    val payload = if (advert) ByteArray(0) else cgiClientIo {
                        exchange.requestBody.readBounded(REQUEST_LIMIT, "HTTP request")
                    }
                    if (!advert && service == UPLOAD) {
                        val decoded = if (encoding.equals("gzip", true)) {
                            GZIPInputStream(payload.inputStream()).use { it.readBounded(REQUEST_LIMIT, "decoded HTTP request") }
                        } else payload
                        receivedUploads.add(decoded.decodeToString())
                    }
                    payload
                } catch (_: FixtureSizeLimitException) {
                    return reply(exchange, 413)
                }
                val env = mutableMapOf(
                    "GIT_PROJECT_ROOT" to realRoot.toString(), "GIT_HTTP_EXPORT_ALL" to "1", "REMOTE_USER" to user,
                    "REQUEST_METHOD" to exchange.requestMethod, "PATH_INFO" to uri.rawPath, "QUERY_STRING" to uri.rawQuery.orEmpty(),
                    "CONTENT_TYPE" to exchange.requestHeaders.getFirst("Content-Type").orEmpty(), "CONTENT_LENGTH" to body.size.toString(),
                    "HTTP_CONTENT_ENCODING" to encoding,
                )
                exchange.requestHeaders.getFirst("Git-Protocol")?.let { env["GIT_PROTOCOL"] = it }
                val gzip = advert && service == RECEIVE && exchange.requestHeaders["Accept-Encoding"].orEmpty()
                    .flatMap { it.split(',') }.any { it.substringBefore(';').trim().equals("gzip", true) }
                runHttpBackend(exchange, dir, env, body, gzip, deadline)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: FixtureRequestTimeout) {
                replyIfUncommitted(exchange, 504)
            } catch (_: CgiClientDisconnected) {
                // A disconnected client has no response left to receive.
            } catch (e: Exception) {
                if (!stopped.get()) fixtureFailures.add(e)
                replyIfUncommitted(exchange, 500)
            }
        }
    }

    private fun authenticate(header: String?): String? {
        if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return null
        val token = try {
            Base64.getDecoder().decode(header.substring(6)).decodeToString()
        } catch (_: IllegalArgumentException) {
            return null
        }
        return when (token) {
            "$WRITER:$WRITER_PASSWORD" -> WRITER
            "$READER:$READER_PASSWORD" -> READER
            else -> null
        }
    }

    private fun runHttpBackend(exchange: HttpExchange, dir: File, env: Map<String, String>, body: ByteArray, gzip: Boolean, deadline: Long) {
        try {
            if (deadline - System.nanoTime() <= 0) throw HttpBackendCancelled()
            withServerProcess(dir, httpBackendCommand, env, deadline) { owned ->
                val process = owned.process
                val stdin = fixtureIo { process.outputStream.use { it.write(body) } }
                val stderr = fixtureIo { process.errorStream.use { it.drainDiagnostic() } }
                fun finish(status: Int?) {
                    val exit = process.waitFor()
                    if (owned.wasCancelled) throw HttpBackendCancelled()
                    val diagnostic = stderr.get(5, SECONDS)
                    // A valid explicit CGI error is an HTTP result, even if Git also exits nonzero.
                    if (status !in 400..599) {
                        if (exit != 0) throw IOException("Fixture HTTP git backend exited $exit: $diagnostic")
                        stdin.get(5, SECONDS)
                    }
                }
                try {
                    process.inputStream.buffered().use { output ->
                        val status = try {
                            readCgiHeaders(exchange, output)
                        } catch (e: EOFException) {
                            finish(null)
                            throw e
                        }
                        relayCgi(exchange, output, gzip, status) { finish(status) }
                    }
                } catch (e: IOException) {
                    if (owned.wasCancelled) throw HttpBackendCancelled()
                    throw e
                } finally {
                    stdin.cancel(true)
                    stderr.cancel(true)
                }
            }
        } catch (_: CgiClientDisconnected) {
            // A response socket write, not a CGI pipe read, detected the client leaving.
        } catch (_: HttpBackendCancelled) {
            replyIfUncommitted(exchange, 504)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            fixtureFailures.add(e)
            replyIfUncommitted(exchange, 500)
        }
    }

    private fun readCgiHeaders(exchange: HttpExchange, output: InputStream): Int {
        var status = 200
        var remaining = 16 * 1024
        while (true) {
            val line = StringBuilder()
            while (true) {
                if (--remaining < 0) throw IOException("Oversize git CGI headers")
                val b = output.read()
                if (b < 0) throw EOFException("Incomplete git CGI headers")
                if (b == '\n'.code) break
                line.append(b.toChar())
            }
            val header = line.toString().removeSuffix("\r")
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon <= 0) throw IOException("Invalid git CGI header")
            val name = header.substring(0, colon)
            val value = header.substring(colon + 1).trim()
            when (name.lowercase()) {
                "status" -> status = value.substringBefore(' ').toIntOrNull()?.takeIf { it in 100..599 }
                    ?: throw IOException("Invalid git CGI status")
                "content-length", "transfer-encoding" -> Unit // HttpServer owns framing.
                else -> exchange.responseHeaders.add(name, value)
            }
        }
        return status
    }

    private fun relayCgi(exchange: HttpExchange, output: InputStream, gzip: Boolean, status: Int, finish: () -> Unit) {
        if (status == 204 || status == 304 || status == 401 || status == 403) {
            output.transferTo(OutputStream.nullOutputStream())
            finish()
            return cgiClientIo { reply(exchange, status) }
        }
        val push = exchange.requestMethod == "POST" && exchange.requestURI.path.endsWith("/$RECEIVE")
        val reply = if (push && status == 200) httpPushReply else PushReply.NORMAL
        if (reply == PushReply.INTERRUPTED) {
            // Complete the real update, but return only the start of the first status packet.
            val prefix = output.readNBytes(3)
            output.transferTo(OutputStream.nullOutputStream())
            finish()
            cgiClientIo {
                exchange.sendResponseHeaders(status, prefix.size.toLong())
                counted(exchange.responseBody).use { it.write(prefix) }
            }
            return
        }
        val compress = (gzip || reply == PushReply.GZIP) && status == 200
        if (compress) exchange.responseHeaders.set("Content-Encoding", "gzip")
        cgiClientIo { exchange.sendResponseHeaders(status, 0) }
        val wire = counted(exchange.responseBody)
        val response = object : OutputStream() {
            override fun write(b: Int) = cgiClientIo { wire.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) = cgiClientIo { wire.write(b, off, len) }
            override fun flush() = cgiClientIo { wire.flush() }
            override fun close() = cgiClientIo { wire.close() }
        }
        response.use {
            if (compress) GZIPOutputStream(response).use { output.copyTo(it); finish() }
            else { output.copyTo(response); finish() }
        }
    }

    private fun replyIfUncommitted(exchange: HttpExchange, status: Int) {
        if (exchange.responseCode < 0 && !stopped.get()) {
            try { reply(exchange, status) } catch (_: IOException) { /* Client is gone. */ }
        }
    }

    private fun reply(exchange: HttpExchange, status: Int) = cgiClientIo { exchange.sendResponseHeaders(status, -1) }

    private fun advanceIfRequested(name: String, n: Int) {
        if (advanceBeforeEachPush) commitDirect(name, "README.md", "moved $n\n".toByteArray())
    }

    private fun faultHttp(exchange: HttpExchange, fault: ReceiveFault, name: String, dir: File) {
        if (fault == ReceiveFault.HANG_UP) return
        if (fault == ReceiveFault.SERVER_ERROR) return reply(exchange, 500)
        val body = when (fault) {
            ReceiveFault.GARBAGE -> GARBAGE
            ReceiveFault.NOT_SMART -> "${git(name, "rev-parse", MAIN)}\t$MAIN\n".toByteArray()
            ReceiveFault.DENIAL_TEXT -> pktLine("# git-receive-pack not permitted on '${httpUrl(name)}'\n")
            else -> pktLine("# service=$RECEIVE\n") + FLUSH + faultPacket(fault, dir)
        }
        exchange.responseHeaders.set("Content-Type", if (fault == ReceiveFault.NOT_SMART) "text/plain" else "application/x-$RECEIVE-advertisement")
        cgiClientIo {
            exchange.sendResponseHeaders(200, body.size.toLong())
            counted(exchange.responseBody).use { it.write(body) }
        }
    }

    private fun faultPacket(fault: ReceiveFault, dir: File): ByteArray = when (fault) {
        ReceiveFault.ERR_LINE -> pktLine("ERR access denied\n")
        ReceiveFault.FIRST_FLUSH -> FLUSH
        ReceiveFault.TRUNCATED, ReceiveFault.BAD_SENTINEL, ReceiveFault.BAD_NAME -> {
            val refs = GitProcess.run(dir, "receive-pack", "--advertise-refs", dir.path)
            val length = refs.copyOfRange(0, 4).decodeToString().toInt(16)
            val first = refs.copyOfRange(4, length).decodeToString()
            val capabilities = first.substringAfter('\u0000')
            val id = GitProcess.text(dir, "rev-parse", MAIN)
            val mainPacket = pktLine("$id $MAIN\u0000$capabilities")
            when (fault) {
                ReceiveFault.TRUNCATED -> mainPacket
                ReceiveFault.BAD_SENTINEL -> pktLine("$id capabilities^{}\u0000$capabilities") + FLUSH
                else -> mainPacket + pktLine("$id main\n") + FLUSH
            }
        }
        else -> error("No packet variant for $fault")
    }

    private inner class GitCommand(private val command: String) : Command {
        private lateinit var input: InputStream
        private lateinit var output: OutputStream
        private lateinit var error: OutputStream
        private lateinit var exit: ExitCallback
        private val commandLock = Any()
        private var work: Future<*>? = null
        private var process: FixtureProcess? = null
        private var destroyed = false

        override fun setInputStream(stream: InputStream) { input = stream }
        override fun setOutputStream(stream: OutputStream) { output = counted(stream) }
        override fun setErrorStream(stream: OutputStream) { error = stream }
        override fun setExitCallback(callback: ExitCallback) { exit = callback }

        override fun start(channel: ChannelSession, env: Environment) {
            val protocol = env.env["GIT_PROTOCOL"]?.let { mapOf("GIT_PROTOCOL" to it) }.orEmpty()
            synchronized(commandLock) {
                if (destroyed) return
                work = workers.submit {
                    try {
                        val code = serve(channel, protocol)
                        if (code != null) {
                            output.flush()
                            error.flush()
                            exit.onExit(code)
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (e: Exception) {
                        if (!stopped.get() && channel.isOpen && !channel.isClosing) {
                            fixtureFailures.add(e)
                            exit.onExit(128)
                        }
                    }
                }
            }
        }

        private fun serve(channel: ChannelSession, protocol: Map<String, String>): Int? {
            val match = SSH_COMMAND.matchEntire(command) ?: return 127
            val (service, name) = match.destructured
            if (".." in name) return 127
            val access = channel.session.getAttribute(keys) ?: return 127
            val dir = repoDir(name) ?: run {
                // A valid upload-pack command against an absent repo has a distinct Git diagnostic.
                if (service == UPLOAD && Files.notExists(realRoot.resolve("${name}.git"), NOFOLLOW_LINKS)) {
                    error.write("fatal: '/${name}.git' does not appear to be a git repository\n".toByteArray())
                    return 128
                }
                return 127
            }
            if (service == RECEIVE) {
                val attempt = sessions.incrementAndGet()
                if (access == Access.READ) {
                    error.write(DENIAL)
                    return 1
                }
                advanceIfRequested(name, attempt)
                receiveFault?.let { fault ->
                    when (fault) {
                        ReceiveFault.HANG_UP -> { channel.close(false); return null }
                        ReceiveFault.GARBAGE, ReceiveFault.NOT_SMART -> { output.write(GARBAGE); return 0 }
                        ReceiveFault.SERVER_ERROR -> {
                            error.write("fatal: unable to create temporary object directory: Permission denied\n".toByteArray())
                            return 128
                        }
                        ReceiveFault.DENIAL_TEXT -> { output.write("zzzz".toByteArray()); output.flush(); error.write(DENIAL); return 1 }
                        else -> { output.write(faultPacket(fault, dir)); return if (fault == ReceiveFault.ERR_LINE) 1 else 0 }
                    }
                }
            }
            return withServerProcess(dir, listOf("git", service.removePrefix("git-"), dir.path), protocol, System.nanoTime() + SECONDS.toNanos(60)) { owned ->
                synchronized(commandLock) {
                    if (destroyed) throw InterruptedException()
                    process = owned
                }
                val git = owned.process
                // Both peers can wait for a packet before sending more data or closing their streams.
                val stdin = fixtureIo { git.outputStream.use { input.relayPackets(it) } }
                val stderr = fixtureIo { git.errorStream.use { it.relayPackets(error) } }
                try {
                    git.inputStream.use { it.relayPackets(output) }
                    git.waitFor()
                    stderr.get(5, SECONDS)
                    git.exitValue()
                } finally {
                    stdin.cancel(true)
                    stderr.cancel(true)
                }
            }
        }

        override fun destroy(channel: ChannelSession) {
            val git = synchronized(commandLock) {
                destroyed = true
                work?.cancel(true)
                process
            }
            git?.close()
        }
    }

    private fun <T> withServerProcess(
        dir: File, command: List<String>, env: Map<String, String>, deadline: Long, useProcess: (FixtureProcess) -> T,
    ): T {
        val (owner, watchdog) = synchronized(processLock) {
            if (stopped.get()) throw InterruptedException("Fixture server is closed")
            val owner = FixtureProcess(GitProcess.builder(dir, command, env))
            running.add(owner)
            owner to deadlines.schedule(owner::cancel, deadline - System.nanoTime(), NANOSECONDS)
        }
        try {
            return useProcess(owner)
        } finally {
            watchdog.cancel(false)
            owner.close()
            running.remove(owner)
        }
    }

    // Count payload bytes, after optional content encoding but before HTTP chunk or SSH framing.
    private fun counted(stream: OutputStream): OutputStream = object : FilterOutputStream(stream) {
        override fun write(b: Int) {
            out.write(b)
            val total = sent.incrementAndGet()
            afterResponseWrite?.invoke(total)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            val total = sent.addAndGet(len.toLong())
            afterResponseWrite?.invoke(total)
        }
    }

    private enum class Access { READ, WRITE }
}

private const val LOOPBACK = "127.0.0.1"
private const val MAIN = "refs/heads/main"
private const val UPLOAD = "git-upload-pack"
private const val RECEIVE = "git-receive-pack"
private const val REQUEST_LIMIT = 32 * 1024 * 1024
// HttpServer cannot signal a disconnect while CGI is silent and no socket I/O is pending.
// Bound every CGI run, leaving one second of the five-second budget to kill and reap.
private const val HTTP_BACKEND_SECONDS = 4L

private class CgiClientDisconnected(cause: IOException) : IOException(cause)
private class HttpBackendCancelled : IOException()

private inline fun <T> cgiClientIo(block: () -> T): T = try {
    block()
} catch (e: FixtureSizeLimitException) {
    throw e
} catch (e: IOException) {
    throw CgiClientDisconnected(e)
}
private val HTTP_PATH = Regex("/($FIXTURE_REPO_NAME)\\.git/(info/refs|$UPLOAD|$RECEIVE)")
private val SSH_COMMAND = Regex("($UPLOAD|$RECEIVE) '/?($FIXTURE_REPO_NAME)\\.git'")
private val OID = Regex("[0-9a-f]{40}")
private val GARBAGE = "zzzz garbage\n".toByteArray()
private val FLUSH = "0000".toByteArray()
private val DENIAL = "FATAL: W any site readonly DENIED by fallthru\n".toByteArray()

private fun pktLine(payload: String): ByteArray {
    val bytes = payload.toByteArray()
    return (bytes.size + 4).toString(16).padStart(4, '0').toByteArray() + bytes
}

private fun InputStream.relayPackets(out: OutputStream) {
    val buffer = ByteArray(8192)
    while (true) {
        val n = read(buffer)
        if (n < 0) return
        out.write(buffer, 0, n)
        out.flush()
    }
}

private fun shellLiteral(value: String): String {
    require('\u0000' !in value) { "NUL cannot appear in a shell literal" }
    return "'" + value.replace("'", "'\\''") + "'"
}

private fun hookRejection(message: String): String = "printf '%s\\n' ${shellLiteral(message)} >&2\nexit 1\n"
