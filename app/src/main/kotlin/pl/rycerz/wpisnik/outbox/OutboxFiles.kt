package pl.rycerz.wpisnik.outbox

import pl.rycerz.wpisnik.data.atomicWrite
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** The store's file operations; tests replace them to fail at exact points. */
internal interface OutboxFiles {
    /** The entries of [dir]; IOException when it cannot be listed. */
    fun list(dir: Path): List<Path>
    fun read(file: Path): ByteArray
    /** [atomicWrite]: stage, sync, then the final rename. False leaves [file] as it was. */
    fun write(file: File, bytes: ByteArray): Boolean
    /** Deletes one file or empty directory; true when it is gone. */
    fun delete(path: Path): Boolean
    /** Makes the entries of [dir] (renames and deletions) durable; false when that failed. */
    fun sync(dir: File): Boolean
}

internal object DiskFiles : OutboxFiles {
    override fun list(dir: Path): List<Path> = try {
        Files.newDirectoryStream(dir).use { it.toList() }
    } catch (e: DirectoryIteratorException) {
        throw e.cause ?: IOException(e)
    }

    override fun read(file: Path): ByteArray = Files.readAllBytes(file)

    override fun write(file: File, bytes: ByteArray): Boolean = atomicWrite(file, bytes)

    override fun delete(path: Path): Boolean = try {
        Files.deleteIfExists(path)
        true
    } catch (_: IOException) {
        false
    }

    override fun sync(dir: File): Boolean = try {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        true
    } catch (_: IOException) {
        false
    }
}
