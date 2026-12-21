package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.util.IO
import org.eclipse.jgit.util.RawParseUtils
import java.io.IOException
import java.io.InputStream

// Room for the 2000 UTF-16 units kept by the outbox, even as multi-byte UTF-8.
internal const val DIAGNOSTIC_BYTES = 8192

/** JGit collects both complete progress lines and an unfinished line. Limit the bytes before either buffer. */
internal class GitPacketInput(private val source: InputStream) : InputStream() {
    private val packet = ByteArray(0xffff)
    private var start = 0
    private var end = 0
    private var rawPack = false
    private var remaining = DIAGNOSTIC_BYTES

    override fun close() = source.close()

    override fun read(): Int {
        if (start == end && !nextPacket()) return if (rawPack) source.read() else -1
        return packet[start++].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (start == end && !nextPacket()) return if (rawPack) source.read(b, off, len) else -1
        val count = minOf(len, end - start)
        packet.copyInto(b, off, start, start + count)
        start += count
        return count
    }

    private fun nextPacket(): Boolean {
        if (rawPack) return false
        val first = source.read()
        if (first < 0) return false
        packet[0] = first.toByte()
        IO.readFully(source, packet, 1, 3)
        // Without side-band negotiation the last part of a fetch is an unframed pack.
        if (RawParseUtils.match(packet, 0, Constants.PACK_SIGNATURE) == 4) {
            rawPack = true
            return expose(4)
        }
        val length = try {
            RawParseUtils.parseHexInt16(packet, 0)
        } catch (e: ArrayIndexOutOfBoundsException) {
            throw IOException("Invalid Git packet length", e)
        }
        if (length <= 4) return expose(4) // Git handles control packets.
        IO.readFully(source, packet, 4, length - 4)
        // Only channel 2 can accumulate. Channel 1 carries data and status. A fatal channel 3
        // packet terminates the operation by itself and is already bounded by the packet size.
        if (packet[4].toInt() != 2) return expose(length)
        // Keep the frame even with no payload. Each progress packet must still finish a
        // timed read, and JGit skips empty sideband bodies before decoding them.
        if (length - 5 <= remaining) {
            remaining -= length - 5
            return expose(length)
        }
        var size = 5 + remaining
        remaining = 0
        // This is a prefix. Never fill unused bytes from a later packet.
        while (size > 5 && packet[size].toInt() and 0xc0 == 0x80) size--
        size.toString(16).padStart(4, '0').toByteArray().copyInto(packet)
        return expose(size)
    }

    private fun expose(size: Int): Boolean {
        start = 0
        end = size
        return true
    }
}

/** JGit copies SSH stderr to a message writer. Keep draining the pipe after returning the prefix. */
internal class GitStderr(private val source: InputStream, private var remaining: Int = DIAGNOSTIC_BYTES) : InputStream() {
    var truncated = false
        private set
    private val single = ByteArray(1)

    override fun close() = source.close()
    override fun read(): Int = if (read(single) < 0) -1 else single[0].toInt() and 0xff

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining == 0) {
            val discard = ByteArray(4096)
            while (source.read(discard) >= 0) truncated = true
            return -1
        }
        val count = source.read(b, off, minOf(len, remaining))
        if (count > 0) remaining -= count
        return count
    }
}
