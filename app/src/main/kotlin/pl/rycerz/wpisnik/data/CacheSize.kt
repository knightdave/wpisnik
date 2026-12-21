package pl.rycerz.wpisnik.data

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

private const val MIB = 1024L * 1024
private const val DAY = 86_400_000L

internal class CacheSize(
    private val threshold: Long = 256 * MIB,
    private val growth: Long = 64 * MIB,
    private val reserve: Long = 32 * MIB,
) {
    /** Count only regular objects and packs. A partial count cannot authorize a rebuild. */
    fun measure(generation: File): Long {
        val repo = repoDir(generation).toPath()
        if (!Files.isDirectory(generation.toPath(), NOFOLLOW_LINKS) || !Files.isDirectory(repo, NOFOLLOW_LINKS)) {
            throw IOException("Missing repository directory")
        }
        var total = 0L
        Files.walkFileTree(repo.resolve("objects"), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) throw IOException("Unexpected entry in object directory")
                total = Math.addExact(total, attrs.size())
                return FileVisitResult.CONTINUE
            }
        })
        return total
    }

    /** Under the repository permit, before contacting the remote. A failed transfer also consumes the day. */
    fun claim(generation: File, previous: Long?, now: Long, free: Long = generation.usableSpace): Boolean {
        val marker = File(generation, "last-rebuild")
        val path = marker.toPath()
        if (!Files.notExists(path, NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) !in 1L..19L) return false
            val last = marker.readText().toLongOrNull() ?: return false
            if (last < 0 || last > now || now - last < DAY) return false
        }
        val bytes = measure(generation)
        if (bytes < threshold || free - reserve < bytes) return false
        if (previous != null && (previous < 0 || bytes - previous < growth)) return false
        return atomicWrite(marker, now.toString().encodeToByteArray())
    }
}
