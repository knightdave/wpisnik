package pl.rycerz.wpisnik.core.git

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.PacketLineIn
import org.eclipse.jgit.transport.RemoteSession
import org.eclipse.jgit.transport.RemoteSession2
import org.eclipse.jgit.transport.SshSessionFactory
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase
import org.eclipse.jgit.transport.sshd.SshdSessionFactory
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.QuotedString
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.PublicKey
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

internal class TrustingKeyDatabase(private val trust: HostKeyTrust, private val uri: URIish? = null) : ServerKeyDatabase {
    @Volatile var rejected: HostKeyOffer? = null
        private set

    override fun lookup(connectAddress: String, remoteAddress: InetSocketAddress, config: ServerKeyDatabase.Configuration) =
        emptyList<PublicKey>()

    override fun accept(
        connectAddress: String,
        remoteAddress: InetSocketAddress,
        key: PublicKey,
        config: ServerKeyDatabase.Configuration,
        provider: CredentialsProvider?,
    ): Boolean {
        // JGit supplies the original connect host, formatted as [host]:port for a non-default port.
        val hasPort = connectAddress.startsWith('[') && "]:" in connectAddress
        val host = uri?.host ?: if (hasPort) connectAddress.substringBeforeLast("]:").removePrefix("[") else connectAddress
        val port = if (uri != null) uri.port.takeIf { it > 0 } ?: 22
            else if (hasPort) connectAddress.substringAfterLast("]:").toInt() else 22
        val offer = HostKeyOffer(host, port, KeyUtils.getKeyType(key), KeyUtils.getFingerPrint(BuiltinDigests.sha256, key))
        return trust.accept(offer).also { if (!it) rejected = offer }
    }
}

internal fun sshFactory(home: File, keyPair: KeyPair, db: TrustingKeyDatabase): SshdSessionFactory =
    SshdSessionFactoryBuilder()
        .setHomeDirectory(home)
        .setSshDirectory(File(home, ".ssh"))
        .setPreferredAuthentications("publickey")
        .setDefaultKeysProvider { listOf(keyPair) }
        .setServerKeyDatabase { _, _ -> db }
        .setConnectorFactory(null) // Never discover an SSH agent via ServiceLoader.
        .build(null)

internal class CountingSshFactory(
    private val delegate: SshdSessionFactory, private val received: AtomicLong, private val transfer: GitTransfer? = null,
) : SshSessionFactory() {
    override fun getSession(uri: URIish, credentialsProvider: CredentialsProvider?, fs: FS, tms: Int): RemoteSession {
        // Until SSH has authenticated there is no session to disconnect. Interrupt only the
        // acquisition wait, never a later job on this pooled thread.
        val caller = Thread.currentThread()
        val lock = Any()
        var connecting = true
        var interrupted = false
        val session: RemoteSession2 = try {
            transfer?.onCancel(unblockReader = true) {
                synchronized(lock) {
                    if (connecting && caller !== Thread.currentThread()) {
                        interrupted = true
                        caller.interrupt()
                    }
                }
            }
            delegate.getSession(uri, credentialsProvider, fs, tms)
        } finally {
            synchronized(lock) {
                connecting = false
                if (interrupted) Thread.interrupted()
            }
        }
        transfer?.onCancel { session.disconnect() }
        return object : RemoteSession2 by session {
            override fun exec(commandName: String, timeout: Int) = watch(session.exec(commandName, timeout))
            override fun exec(commandName: String, environment: MutableMap<String, String>, timeout: Int) =
                watch(session.exec(commandName, environment, timeout))
        }
    }

    private fun watch(process: Process): Process = object : Process() {
        init {
            transfer?.onCancel { process.destroy() }
            transfer?.onCancel { process.inputStream.close() }
            transfer?.onCancel { process.errorStream.close() }
        }
        private val stdout = GitPacketInput(CountingInput(process.inputStream, received))
        private val stderr = GitStderr(process.errorStream)
        override fun getInputStream() = stdout
        override fun getOutputStream() = process.outputStream
        override fun getErrorStream() = stderr
        override fun waitFor() = process.waitFor()
        override fun waitFor(timeout: Long, unit: TimeUnit) = process.waitFor(timeout, unit)
        override fun exitValue() = process.exitValue()
        override fun destroy() = process.destroy()
    }

    override fun getType() = delegate.type
}

internal class CountingInput(input: InputStream, private val received: AtomicLong) : FilterInputStream(input) {
    override fun read(): Int = super.read().also { if (it >= 0) received.incrementAndGet() }
    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, len).also { if (it > 0) received.addAndGet(it.toLong()) }
    override fun skip(n: Long): Long = super.skip(n).also { received.addAndGet(it) }
}

internal sealed interface ReceiveProbe {
    data object Advertised : ReceiveProbe
    data class Ended(
        val stdoutBytes: Long,
        val exit: Int?,
        val stderr: String,
        val reason: String,
        val failure: InvalidReceiveAdvertisement? = null,
    ) : ReceiveProbe
}

internal fun probeReceivePack(
    factory: SshSessionFactory, uri: URIish, fs: FS, timeoutSeconds: Int, transfer: GitTransfer? = null,
): ReceiveProbe {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds.toLong())
    val stdoutBytes = AtomicLong()
    val stderr = ByteArrayOutputStream()
    val resources = ProbeResources(factory)
    val task = FutureTask {
        resources.use {
            val session = factory.getSession(uri, null, fs, TimeUnit.SECONDS.toMillis(timeoutSeconds.toLong()).toInt())
            resources.setSession(session)
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return@use ReceiveProbe.Ended(0, null, "", "timeout")
            val path = uri.path.let { if (uri.scheme != null && it.startsWith("/~")) it.substring(1) else it }
            // exec takes seconds; the watchdog enforces the unrounded shared deadline.
            val seconds = ((remaining - 1) / TimeUnit.SECONDS.toNanos(1) + 1).toInt()
            val process = session.exec("git-receive-pack " + QuotedString.BOURNE.quote(path), seconds)
            resources.setProcess(process)
            val completeStderr = AtomicBoolean()
            val drain = thread(isDaemon = true, name = "wpisnik-receive-stderr") {
                completeStderr.set(drainStderr(process.errorStream, stderr))
            }
            val failure = try {
                packetValidation(CountingInput(process.inputStream, stdoutBytes), ::validateReceiveAdvertisement)
                null
            } catch (e: InvalidReceiveAdvertisement) {
                e
            }
            if (failure == null && System.nanoTime() < deadline) {
                // A flush contains no commands, so it cannot change refs or run push hooks.
                process.outputStream.use { it.write(FLUSH_PACKET) }
            }
            val exit = waitForProbeExit(process, drain, deadline)
            val diagnostic = stderr.toString(Charsets.UTF_8.name())
            when {
                System.nanoTime() >= deadline -> ReceiveProbe.Ended(stdoutBytes.get(), exit, diagnostic, "timeout", failure)
                failure == null && exit != null -> ReceiveProbe.Advertised
                // An exit without its complete stderr is not proof of write denial.
                else -> ReceiveProbe.Ended(stdoutBytes.get(), exit.takeIf { completeStderr.get() },
                    diagnostic, failure?.reason ?: "truncated", failure)
            }
        }
    }
    transfer?.onCancel {
        if (task.cancel(true)) resources.close()
    }
    val timer = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "wpisnik-receive-deadline").apply { isDaemon = true }
    }
    val watchdog = timer.schedule({
        if (task.cancel(true)) resources.close()
    }, deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
    try {
        // getSession can spend time authenticating before handing us a session to close.
        thread(isDaemon = true, name = "wpisnik-receive-probe") { task.run() }
        return task.get()
    } catch (e: CancellationException) {
        return ReceiveProbe.Ended(stdoutBytes.get(), null, stderr.toString(Charsets.UTF_8.name()), "timeout")
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: InterruptedException) {
        task.cancel(true)
        resources.close()
        Thread.currentThread().interrupt()
        throw e
    } finally {
        watchdog.cancel(false)
        timer.shutdown()
    }
}

/** A deadline may arrive while getSession or exec is still acquiring a resource. */
private class ProbeResources(private val factory: SshSessionFactory) : AutoCloseable {
    private var session: RemoteSession? = null
    private var process: Process? = null
    private var closed = false

    @Synchronized fun setSession(value: RemoteSession) {
        if (closed) {
            factory.releaseSession(value)
            throw InterruptedException()
        }
        session = value
    }

    @Synchronized fun setProcess(value: Process) {
        if (closed) {
            value.destroy()
            throw InterruptedException()
        }
        process = value
    }

    override fun close() {
        val (proc, connected) = synchronized(this) {
            if (closed) return
            closed = true
            process to session
        }
        try {
            proc?.destroy()
        } finally {
            connected?.let(factory::releaseSession)
        }
    }
}

private fun waitForProbeExit(process: Process, drain: Thread, deadline: Long): Int? {
    val millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
    if (millis <= 0 || !process.waitFor(millis, TimeUnit.MILLISECONDS)) return null
    val drainMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
    if (drainMillis > 0) drain.join(drainMillis)
    return try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
}

private fun drainStderr(input: InputStream, kept: ByteArrayOutputStream): Boolean {
    try {
        GitStderr(input, 4096).use {
            it.copyTo(kept)
            return !it.truncated
        }
    } catch (_: IOException) {
        // A failed stderr read is not a complete write-denial diagnostic.
        return false
    }
}

private val FLUSH_PACKET = byteArrayOf(48, 48, 48, 48)
internal const val MAX_ADVERTISEMENT = 4 * 1024 * 1024
private val ADVERTISED_ID = Regex("[0-9a-f]{40}")

// Called with the guarded stream from packetValidation, directly or after HTTP decoding.
internal fun validateReceiveAdvertisement(input: InputStream) {
    val packets = PacketLineIn(AdvertisementInput(input, MAX_ADVERTISEMENT))
    var first = true
    var empty = false
    while (true) {
        val line = packets.readString()
        if (PacketLineIn.isEnd(line)) {
            if (first) throw InvalidReceiveAdvertisement("malformed")
            return
        }
        if (line.startsWith("ERR ")) throw InvalidReceiveAdvertisement("err")
        if (empty || line.length < 42 || line[40] != ' ') throw InvalidReceiveAdvertisement("malformed")
        val id = line.substring(0, 40)
        if (!ADVERTISED_ID.matches(id)) throw InvalidReceiveAdvertisement("malformed")
        val refAndCaps = line.substring(41)
        val nul = refAndCaps.indexOf('\u0000')
        if (first && (nul < 0 || nul != refAndCaps.lastIndexOf('\u0000')) || !first && nul >= 0) {
            throw InvalidReceiveAdvertisement("malformed")
        }
        val name = if (first) refAndCaps.substring(0, nul) else refAndCaps
        val zero = id.all { it == '0' }
        if (zero || name == "capabilities^{}") {
            if (!first || !zero || name != "capabilities^{}") throw InvalidReceiveAdvertisement("malformed")
            empty = true
        } else if (name != ".have" && !(name.startsWith("refs/") && Repository.isValidRefName(name))) {
            throw InvalidReceiveAdvertisement("malformed")
        }
        first = false
    }
}

internal class AdvertisementInput(input: InputStream, private var left: Int) : FilterInputStream(input) {
    override fun read(): Int {
        if (left == 0) throw AdvertisementTooLong()
        return super.read().also { if (it >= 0) left-- }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (left == 0) throw AdvertisementTooLong()
        return super.read(b, off, minOf(len, left)).also { if (it > 0) left -= it }
    }
}

internal class InvalidReceiveAdvertisement(val reason: String, cause: IOException? = null) :
    IOException("receive-pack advertisement: $reason", cause)

// PacketLineIn reports bad lengths as a plain IOException. Tag exceptions at the raw stream so
// packet and gzip failures can be classified without mistaking socket I/O for bad framing.
internal fun packetValidation(raw: InputStream, read: (InputStream) -> Unit) {
    val guarded = object : FilterInputStream(raw) {
        override fun read(): Int = transportRead { super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = transportRead { super.read(b, off, len) }
    }
    try {
        read(guarded)
    } catch (e: TransportReadFailure) {
        throw e.original
    } catch (e: InvalidReceiveAdvertisement) {
        throw e
    } catch (e: AdvertisementTooLong) {
        throw InvalidReceiveAdvertisement("too-long", e)
    } catch (e: EOFException) {
        throw InvalidReceiveAdvertisement("truncated", e)
    } catch (e: IOException) {
        throw InvalidReceiveAdvertisement("malformed", e)
    }
}

private inline fun transportRead(read: () -> Int): Int = try {
    read()
} catch (e: IOException) {
    throw TransportReadFailure(e)
}

private class TransportReadFailure(val original: IOException) : IOException(original)
private class AdvertisementTooLong : IOException()
