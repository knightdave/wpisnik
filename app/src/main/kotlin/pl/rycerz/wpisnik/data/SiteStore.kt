package pl.rycerz.wpisnik.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.site.SiteProfile
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom

const val SITE_DIR = "sites/main"

@Serializable
data class Site(
    val address: String,
    val branch: String?, // Requested branch. Null uses the remote's default.
    val profile: SiteProfile,
    val author: Identity? = null,
    val resolvedBranch: String? = null, // Display only.
    val generation: String = "0",
)

/** Share one store per site among concurrent callers. */
class SiteStore(private val dir: File) {
    private val presence = MutableStateFlow(false)
    val hasSite = presence.asStateFlow()

    private val record = File(dir, "site.json")
    private val generations = File(dir, "gen")

    @Synchronized
    fun load(): Site? = try {
        val path = record.toPath()
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            val text = Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true)
            siteJson.decodeFromString<Site>(text).takeIf { generationId.matches(it.generation) }
        } else null
    } catch (_: SerializationException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    @Synchronized
    fun save(site: Site): Boolean {
        if (!generationId.matches(site.generation) || RemoteAddress.parse(site.address) == null) return false
        val previous = load()
        val written = try {
            val bytes = siteJson.encodeToString(site).encodeToByteArray(throwOnInvalidSequence = true)
            Files.createDirectories(dir.toPath())
            atomicWrite(record, bytes)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (written) presence.value = true
        if (written && previous != null && previous.generation != site.generation) {
            // A cleanup failure cannot undo the write. Startup sweeps any orphan.
            if (isGenerationRootDirectory()) deleteTree(generationDir(previous).toPath())
        }
        return written
    }

    @Synchronized
    fun update(change: (Site) -> Site?): Boolean {
        val current = load() ?: return false
        val changed = change(current) ?: return false
        return save(changed)
    }

    @Synchronized
    fun create(site: Site): Boolean = recordIsAbsent() && save(site)

    @Synchronized
    fun newGeneration(): File {
        val root = generations.toPath()
        Files.createDirectories(root)
        if (!isGenerationRootDirectory()) throw NotDirectoryException(root.toString())
        while (true) {
            val id = ByteArray(8).also(generationRandom::nextBytes).toHexString()
            try {
                return Files.createDirectory(root.resolve(id)).toFile()
            } catch (_: FileAlreadyExistsException) {
                // Retry a collision without reusing the existing directory.
            }
        }
    }

    @Synchronized
    fun generationDir(site: Site): File {
        require(generationId.matches(site.generation)) { "Invalid site generation" }
        return File(generations, site.generation)
    }

    @Synchronized
    fun sweep() {
        val current = load()
        presence.value = current != null
        if (current == null && !recordIsAbsent()) return
        if (!isGenerationRootDirectory()) return
        val children = try { generations.listFiles() } catch (_: SecurityException) { null } ?: return
        for (child in children) {
            if (child.name != current?.generation) deleteTree(child.toPath())
        }
    }

    @Synchronized
    fun clear(): Boolean {
        // Never discard a generation while the record could still name it.
        if (!deletePath(record.toPath())) return false
        presence.value = false
        val stageRemoved = deletePath(File(dir, "site.json.tmp").toPath())
        val generationsRemoved = deleteTree(generations.toPath())
        return stageRemoved && generationsRemoved
    }

    // Unlike !exists, notExists is false when existence cannot be determined.
    private fun recordIsAbsent(): Boolean = try {
        Files.notExists(record.toPath(), NOFOLLOW_LINKS)
    } catch (_: SecurityException) {
        false
    }

    private fun isGenerationRootDirectory(): Boolean = try {
        Files.isDirectory(generations.toPath(), NOFOLLOW_LINKS)
    } catch (_: SecurityException) {
        false
    }
}

private val siteJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val generationId = Regex("0|[0-9a-f]{16}")
private val generationRandom = SecureRandom()

private fun deletePath(path: Path): Boolean = try {
    Files.deleteIfExists(path)
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}

private fun deleteTree(path: Path): Boolean = try {
    if (!Files.notExists(path, NOFOLLOW_LINKS)) {
        // walkFileTree does not follow links by default, including at the tree root.
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return CONTINUE
            }
        })
    }
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}
