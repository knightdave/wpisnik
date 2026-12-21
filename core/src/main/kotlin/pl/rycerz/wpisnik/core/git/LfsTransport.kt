package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UserAgent
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.QuotedString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.CookieHandler
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.URLStreamHandler
import java.security.KeyPair
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/** Bound the whole operation, including SSH authentication, blocked writes and slow response bodies. */
internal fun uploadLfs(
    remote: RemoteSpec, branch: String, home: File, fs: FS, key: KeyPair?, trust: HostKeyTrust,
    access: LfsAccess, photos: Collection<ByteArray>, local: Config, tip: ByteArray?,
    transfer: GitTransfer, remainingMillis: Long,
) {
    val io = GitTransfer()
    val task = FutureTask {
        val wire = LfsTransport(remote, home, fs, key, trust, io, remainingMillis)
        LfsUpload(remote, branch, access, wire).send(photos, local, tip)
    }
    fun stop() {
        io.cancel()
        task.cancel(true)
    }
    try {
        transfer.onCancel(unblockReader = true, close = ::stop)
        if (remainingMillis <= 0) throw LfsFailure(LfsProblem.Retry)
        thread(isDaemon = true, name = "wpisnik-lfs") { task.run() }
        task.get(remainingMillis, TimeUnit.MILLISECONDS)
        transfer.ensureActive()
    } catch (_: TimeoutException) {
        stop()
        throw LfsFailure(LfsProblem.Retry)
    } catch (_: InterruptedException) {
        stop()
        Thread.currentThread().interrupt()
        throw CancellationException()
    } catch (failure: ExecutionException) {
        transfer.ensureActive()
        throw failure.cause ?: failure
    } finally {
        transfer.finishedCall()
    }
}

private class LfsTransport(
    private val remote: RemoteSpec,
    private val home: File,
    private val fs: FS,
    private val key: KeyPair?,
    private val trust: HostKeyTrust,
    private val io: GitTransfer,
    private val budgetMillis: Long,
) : LfsWire {
    override fun request(method: String, uri: URI, headers: Map<String, String>, body: ByteArray): LfsReply {
        io.ensureActive()
        validLfs(CookieHandler.getDefault() == null)
        val address = URI(uri.toASCIIString()).toURL()
        var connection: HttpsURLConnection? = null
        // JGit opens the URL itself. Retain the platform connection only for cancellation and cleanup.
        val url = URL(null, uri.toASCIIString(), object : URLStreamHandler() {
            override fun openConnection(u: URL): HttpsURLConnection {
                val https = address.openConnection(Proxy.NO_PROXY) as HttpsURLConnection
                connection = https
                io.onCancel { https.disconnect() }
                return https
            }
        })
        try {
            val http = JDKHttpConnectionFactory().create(url)
            http.setInstanceFollowRedirects(false)
            http.setUseCaches(false)
            http.setConnectTimeout(30_000)
            // The final bytes may still be buffered locally while we wait for the PUT reply.
            // Keep the whole upload under the caller's deadline, including that wait.
            val readMillis = if (method == "PUT") budgetMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 30_000
            http.setReadTimeout(readMillis)
            http.setRequestMethod(method)
            http.setDoOutput(true)
            http.setRequestProperty("User-Agent", UserAgent.get() ?: "JGit")
            headers.forEach { (name, value) -> http.setRequestProperty(name, value) }
            http.setFixedLengthStreamingMode(body.size)
            io.ensureActive()
            // A cancelled connection can still finish opening. Check before sending headers and body.
            http.connect()
            io.ensureActive()
            http.outputStream.use {
                io.ensureActive()
                it.write(body)
            }
            val code = http.responseCode
            val data = if (code in 200..299) http.inputStream.use { it.bounded(LFS_RESPONSE_LIMIT) }
                else byteArrayOf()
            return LfsReply(code, data)
        } finally {
            connection?.disconnect()
            io.finishedCall()
        }
    }

    override fun authenticate(): ByteArray {
        io.ensureActive()
        val uri = URIish(remote.url)
        val path = if (uri.scheme == null) uri.path else uri.path.removePrefix("/")
        validLfs(path.isNotBlank() && !path.startsWith('-') && path.split('/').none { it == ".." || it == "." })
        val keys = TrustingKeyDatabase(trust, uri)
        val factory = sshFactory(home, checkNotNull(key), keys)
        try {
            val session = factory.getSession(uri, null, fs, 30_000)
            try {
                io.onCancel { session.disconnect() }
                val command = "git-lfs-authenticate " + QuotedString.BOURNE.quote(path) + " upload"
                val process = session.exec(command, 30)
                try {
                    io.onCancel { process.destroy() }
                    val diagnostic = FutureTask { process.errorStream.use { it.bounded(8192) } }
                    thread(isDaemon = true, name = "wpisnik-lfs-diagnostic") { diagnostic.run() }
                    process.outputStream.close()
                    val data = process.inputStream.use { it.bounded(64 * 1024) }
                    if (!process.waitFor(30, TimeUnit.SECONDS)) throw LfsFailure(LfsProblem.Retry)
                    val error = diagnostic.get(30, TimeUnit.SECONDS)
                    val code = try {
                        process.exitValue()
                    } catch (_: IllegalThreadStateException) {
                        // A closed channel alone gives no command result.
                        throw LfsFailure(LfsProblem.Retry)
                    }
                    if (code != 0) throw LfsFailure(sshProblem(code, error.decodeToString()))
                    return data
                } finally {
                    process.destroy()
                }
            } finally {
                factory.releaseSession(session)
            }
        } catch (failure: Exception) {
            io.ensureActive()
            keys.rejected?.let { throw LfsFailure(LfsProblem.Trust, rejected = it) }
            if (failure.toGitError(null, null) is GitError.AuthRefused) throw LfsFailure(LfsProblem.Access)
            if (failure is TimeoutException) throw LfsFailure(LfsProblem.Retry)
            throw failure
        } finally {
            factory.close()
            io.finishedCall()
        }
    }
}

private val unavailableCommand = Regex(
    """^(?:fatal: )?(?:(?:unknown|unsupported) (?:git/gitolite )?command:|unrecognized command) ['"]?git-lfs-authenticate(?:[ '"\r\n]|$)""",
    RegexOption.IGNORE_CASE,
)

internal fun sshProblem(exit: Int, diagnostic: String): LfsProblem {
    val reply = diagnostic.trim()
    return if (exit == 127 || reply == "Forgejo: Unknown git command" || unavailableCommand.containsMatchIn(reply))
        LfsProblem.Missing else LfsProblem.Access
}

private fun InputStream.bounded(limit: Int): ByteArray {
    val buffer = ByteArray(8192)
    val result = ByteArrayOutputStream()
    while (true) {
        val count = read(buffer)
        if (count < 0) return result.toByteArray()
        validLfs(count <= limit - result.size())
        result.write(buffer, 0, count)
    }
}
