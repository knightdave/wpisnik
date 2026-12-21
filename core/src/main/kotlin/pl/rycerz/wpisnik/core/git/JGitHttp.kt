package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.transport.PacketLineIn
import org.eclipse.jgit.transport.http.HttpConnection
import org.eclipse.jgit.transport.http.JDKHttpConnection
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.URLStreamHandler
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

internal class NotSmartHttp : IOException("remote did not speak smart Git HTTP")
internal class OtherOriginRefused : IOException("HTTP connection outside the configured remote origin")

internal class RemoteOnlyHttp(
    remoteUrl: String, private val received: AtomicLong, private val transfer: GitTransfer? = null,
) : JDKHttpConnectionFactory(), AutoCloseable {
    private val reader = if (transfer == null) null else Executors.newSingleThreadExecutor { job ->
        Thread(job, "wpisnik-http-body").apply { isDaemon = true }
    }

    override fun close() { reader?.shutdownNow() }

    private val origin = URI(remoteUrl).toURL()
    private val advertPath = origin.path.let { if (it.endsWith('/')) it else "$it/" } + "info/refs"
    @Volatile var redirectTarget: String? = null
        private set
    @Volatile var receiveAdvertisementStatus: Int? = null
        private set

    override fun create(url: URL): HttpConnection = Watched(sameOrigin(url))
    override fun create(url: URL, proxy: Proxy?): HttpConnection = Watched(sameOrigin(url), proxy)

    private fun sameOrigin(url: URL): URL {
        if (!origin.protocol.equals(url.protocol, ignoreCase = true) || !origin.host.equals(url.host, ignoreCase = true) ||
            origin.effectivePort() != url.effectivePort()
        ) throw OtherOriginRefused()
        redirectTarget?.let { throw GitError.Redirected(it) }
        val attempt = transfer ?: return url
        // JGit opens its own connection. Keep the platform handler, proxy and TLS policy of the checked URL.
        return URL(null, url.toExternalForm(), object : URLStreamHandler() {
            override fun openConnection(u: URL) = track(url.openConnection() as HttpURLConnection)
            override fun openConnection(u: URL, proxy: Proxy) = track(url.openConnection(proxy) as HttpURLConnection)

            private fun track(connection: HttpURLConnection): HttpURLConnection {
                attempt.onCancel { connection.disconnect() }
                return connection
            }
        })
    }

    private inner class Watched : JDKHttpConnection {
        constructor(url: URL) : super(url) { setInstanceFollowRedirects(false) }
        constructor(url: URL, proxy: Proxy?) : super(url, proxy) { setInstanceFollowRedirects(false) }

        private fun advertisementService(): String? {
            if (requestMethod != "GET") return null
            if (getURL().path != advertPath) throw NotSmartHttp()
            return when (getURL().query) {
                "service=git-upload-pack" -> "git-upload-pack"
                "service=git-receive-pack" -> "git-receive-pack"
                else -> throw NotSmartHttp()
            }
        }

        override fun getResponseCode(): Int {
            val service = advertisementService()
            val code = super.getResponseCode()
            if (code in 300..399 && redirectTarget == null) {
                val location = getHeaderField("Location")
                // URI.resolve changes the existing behavior for empty and same-scheme Locations.
                redirectTarget = try { URL(getURL(), location.orEmpty()).toExternalForm() }
                catch (_: MalformedURLException) { location ?: getURL().toExternalForm() }
            }
            if (service == "git-receive-pack") receiveAdvertisementStatus = code
            return code
        }

        // For service replies we decode before inspecting packets. JGit must not inflate them twice.
        override fun getHeaderField(name: String?): String? =
            if (requestMethod == "POST" && name.equals("Content-Encoding", true)) null else super.getHeaderField(name)

        override fun getInputStream(): InputStream {
            val service = advertisementService()
            val advertised = service != null && getResponseCode() == HttpURLConnection.HTTP_OK
            if (advertised && contentType != "application/x-$service-advertisement") {
                val failure = NotSmartHttp()
                try { super.getInputStream().close() } catch (e: Exception) { failure.addSuppressed(e) }
                throw failure
            }
            val raw = super.getInputStream()
            val input = if (transfer == null) raw else TransferBody(raw, transfer, checkNotNull(reader))
            if (requestMethod == "POST") {
                val counted = CountingInput(input, received)
                return try {
                    val encoding = super.getHeaderField("Content-Encoding")
                    val decoded = if (encoding == "gzip" || encoding == "x-gzip") GZIPInputStream(counted) else counted
                    GitPacketInput(decoded)
                } catch (e: IOException) {
                    counted.close()
                    throw e
                }
            }
            val body = if (advertised && service == "git-receive-pack") {
                replayValidReceiveAdvertisement(input, getHeaderField("Content-Encoding"))
            } else input
            return CountingInput(body, received)
        }

        override fun getHeaderFields(): Map<String?, List<String>> {
            val headers = super.getHeaderFields()
            return buildMap {
                val challenges = mutableListOf<String>()
                for ((name, values) in headers) {
                    if (name.equals("WWW-Authenticate", ignoreCase = true)) {
                        values.flatMapTo(challenges) { it.withoutNegotiateChallenges() }
                    } else {
                        put(name, values)
                    }
                }
                if (challenges.isNotEmpty()) put("WWW-Authenticate", challenges)
            }
        }
    }
}

// Some platform connections serialize close with a blocked read. A cancelled setup can release
// the repository immediately. Only this response and its private buffer can outlive that setup.
private class TransferBody(
    private val raw: InputStream, private val transfer: GitTransfer, private val worker: Executor,
) : InputStream() {
    private val buffer = ByteArray(32 * 1024)
    private var offset = 0
    private var limit = 0
    @Volatile private var waiting: FutureTask<Int>? = null

    init {
        transfer.onCancel(unblockReader = true) { waiting?.cancel(true) }
        transfer.onCancel { raw.close() }
    }

    private fun availableByte(): Boolean {
        transfer.ensureActive()
        if (offset < limit) return true
        if (limit == -1) return false
        val source = raw
        val target = buffer
        val read = FutureTask { source.read(target) }
        waiting = read
        try {
            transfer.ensureActive()
            worker.execute(read)
            limit = read.get()
            offset = 0
            return limit > 0
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            waiting = null
        }
    }

    override fun read(): Int = if (availableByte()) buffer[offset++].toInt() and 255 else -1

    override fun read(bytes: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!availableByte()) return -1
        val count = minOf(len, limit - offset)
        buffer.copyInto(bytes, off, offset, offset + count)
        offset += count
        return count
    }

    override fun close() {
        if (!transfer.cancelled) raw.close()
    }
}

private fun URL.effectivePort() = if (port == -1) defaultPort else port

// A comma outside a quoted-string starts another challenge unless followed by an auth-param (token OWS '=').
// JGit expects one challenge per value and splits the scheme at a literal space.
private fun String.withoutNegotiateChallenges(): List<String> = buildList {
    var start = 0
    var quoted = false
    var escaped = false
    fun addChallenge(end: Int) {
        val challenge = substring(start, end).trim(' ', '\t')
        val scheme = challenge.takeWhile { it.isHttpTokenChar() }
        if (scheme.isEmpty() || scheme.equals("Negotiate", ignoreCase = true)) return
        val rest = challenge.substring(scheme.length)
        if (rest.isEmpty()) add(scheme)
        else if (rest[0] == ' ' || rest[0] == '\t') add("$scheme ${rest.trimStart(' ', '\t')}")
    }
    val field = this@withoutNegotiateChallenges
    var i = 0
    while (i < field.length) {
        val c = field[i++]
        when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            !quoted && c == ',' -> {
                val end = i - 1
                while (i < field.length && (field[i] == ',' || field[i] == ' ' || field[i] == '\t')) i++
                if (!startsAuthParam(i)) {
                    addChallenge(end)
                    start = i
                }
            }
        }
    }
    addChallenge(length)
}

private fun String.startsAuthParam(start: Int): Boolean {
    var i = start
    while (i < length && this[i].isHttpTokenChar()) i++
    if (i == start) return false
    while (i < length && (this[i] == ' ' || this[i] == '\t')) i++
    return i < length && this[i] == '='
}

private fun Char.isHttpTokenChar(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this in "!#$%&'*+-.^_`|~"

private fun replayValidReceiveAdvertisement(raw: InputStream, encoding: String?): InputStream {
    val copy = ByteArrayOutputStream()
    fun inspect(decoded: InputStream) {
        val header = PacketLineIn(AdvertisementInput(decoded, MAX_ADVERTISEMENT))
        if (header.readString() != "# service=git-receive-pack") throw InvalidReceiveAdvertisement("malformed")
        while (!PacketLineIn.isEnd(header.readString())) {
            // Same service header handling as JGit: ignore the remaining header packets.
        }
        validateReceiveAdvertisement(decoded)
    }
    try {
        packetValidation(raw) { input ->
            // Bound the replay buffer as well as decoded packets (including the service header).
            val copying = object : FilterInputStream(AdvertisementInput(input, 3 * MAX_ADVERTISEMENT)) {
                override fun read(): Int = super.read().also { if (it >= 0) copy.write(it) }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) copy.write(b, off, it) }
                override fun close() = Unit // The inflater does not own the stream we will replay.
            }
            if (encoding == "gzip" || encoding == "x-gzip") GZIPInputStream(copying).use(::inspect) else inspect(copying)
        }
        return SequenceInputStream(copy.toByteArray().inputStream(), raw)
    } catch (e: Throwable) {
        try { raw.close() } catch (closeError: Exception) {
            if (closeError !== e) e.addSuppressed(closeError)
        }
        throw e
    }
}
