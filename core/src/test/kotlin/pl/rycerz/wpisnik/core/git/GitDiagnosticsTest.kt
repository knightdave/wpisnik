package pl.rycerz.wpisnik.core.git

import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException

class GitDiagnosticsTest {
    private fun packet(channel: Int, body: String) =
        (body.encodeToByteArray().size + 5).toString(16).padStart(4, '0') + channel.toChar() + body

    @Test fun progressIsLimitedAcrossPacketsWithoutLosingDataOrErrors() {
        val progress = packet(2, "p".repeat(8190))
        val data = packet(1, "PACK" + "x".repeat(40_000))
        val status = packet(1, "000eunpack ok\n0000")
        val fatal = packet(3, "refused")
        val input = progress + data + packet(2, "ał") + packet(2, "ignored") + status + fatal + "0000"
        assertEquals(progress + data + packet(2, "a") + packet(2, "") + status + fatal + "0000",
            GitPacketInput(input.byteInputStream()).readBytes().decodeToString())
        val raw = "0008NAK\nPACK" + packet(2, "literal".repeat(4000))
        assertEquals(raw, GitPacketInput(raw.byteInputStream()).readBytes().decodeToString())
    }

    @Test fun excessProgressStillCompletesAReadAndNeverReplaysAtEof() {
        val prefix = packet(2, "p".repeat(8192))
        val stream = GitPacketInput((prefix + packet(2, "discard")).byteInputStream())
        assertEquals(prefix, stream.readNBytes(prefix.length).decodeToString())
        val frame = ByteArray(16)
        assertEquals(5, stream.read(frame))
        assertEquals(packet(2, ""), frame.decodeToString(endIndex = 5))
        assertEquals(-1, stream.read())
        assertThrows(EOFException::class.java) {
            GitPacketInput((prefix + "000a\u0002xx").byteInputStream()).readBytes()
        }
    }

    @Test fun stderrDrainsTheRestOfThePipe() {
        val input = ("x".repeat(8192) + "discard").byteInputStream()
        val stderr = GitStderr(input)
        assertEquals("x".repeat(8192), stderr.readBytes().decodeToString())
        assertTrue(stderr.truncated)
        assertEquals(-1, input.read())
        val exact = GitStderr("denied".byteInputStream(), 6)
        assertEquals("denied", exact.readBytes().decodeToString())
        assertFalse(exact.truncated)
    }
}
