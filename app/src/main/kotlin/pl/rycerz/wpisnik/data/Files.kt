package pl.rycerz.wpisnik.data

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

/**
 * Writes and syncs <name>.tmp beside [file], then atomically replaces [file]. The caller
 * serializes writes to the same target. True means the rename happened; false on an I/O failure
 * leaves the target untouched. Nothing runs after the move. The directory is not synced, so
 * process death is safe, but power loss may undo the rename.
 */
internal fun atomicWrite(file: File, bytes: ByteArray): Boolean {
    val target = file.toPath()
    val stage = target.resolveSibling("${file.name}.tmp")
    var created = false
    return try {
        // Drop a stage left by a killed process; never truncate a file through an old link.
        Files.deleteIfExists(stage)
        FileChannel.open(stage, CREATE_NEW, WRITE).use { channel ->
            created = true
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        Files.move(stage, target, ATOMIC_MOVE, REPLACE_EXISTING)
        true
    } catch (_: IOException) {
        if (created) {
            try {
                Files.deleteIfExists(stage)
            } catch (_: IOException) {
                // The next write can discard a leftover stage.
            }
        }
        false
    }
}
