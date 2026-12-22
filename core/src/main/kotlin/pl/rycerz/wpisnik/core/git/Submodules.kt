package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.errors.ConfigInvalidException
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.Repository
import java.nio.charset.CharacterCodingException

private const val MAX_CONFIG = 64 * 1024
internal const val MODULES = ".gitmodules"

class NestedSubmodule : IllegalArgumentException("The selected folder belongs to a nested submodule")

/** One selected link in a particular parent tree. Discovery has no child network access. */
class Submodule internal constructor(
    internal val parentUrl: String,
    internal val parentBranch: String,
    val parentTip: String,
    internal val modules: TreeEntry,
    val path: String,
    val pin: String,
    val url: String,
    val branch: String?,
) {
    /** Resolve before asking for access. Anonymous Git addresses are never opened. */
    fun destination(alternative: String? = null): RemoteAddress {
        val address = if (url.startsWith("git://")) {
            requireNotNull(alternative).also {
                require(!it.startsWith("git://") && repositoryKey(it) == repositoryKey(url))
            }
        } else {
            require(alternative == null || alternative == url)
            url
        }
        return requireNotNull(RemoteAddress.parse(address))
    }

    /** Freeze the first HEAD choice and refuse a missing branch on later checks. */
    fun bind(remote: RemoteAddress, check: CheckResult, frozen: String? = null): ChildDestination {
        require(destination(remote.url) == remote && check.canPush)
        val name = branch ?: frozen ?: check.headBranch
        require(frozen == null || frozen == name)
        require(validBranch(name) && name in check.branches)
        return ChildDestination(this, remote, name)
    }

    /** Translate a parent folder once, using entries at the child's pinned revision. */
    fun childPath(folder: String, entries: List<TreeEntry>): String {
        require(validPath(folder) && under(folder, path))
        val inside = folder.removePrefix(path).removePrefix("/")
        if (entries.any { it.mode == FileMode.GITLINK.bits && under(inside, it.path) }) throw NestedSubmodule()
        return inside
    }
}

class ChildDestination internal constructor(val module: Submodule, val remote: RemoteAddress, val branch: String)

/** Only a checked successor at the selected child tip may be used in a parent change. */
class GitlinkUpdate internal constructor(internal val module: Submodule, internal val commit: String)

private fun validBranch(name: String) = name != "HEAD" && !name.startsWith("-") && !name.startsWith("refs/") &&
    name.length in 1..1024 && Charsets.UTF_8.newEncoder().canEncode(name) && Repository.isValidRefName("refs/heads/$name")

private fun validPath(path: String) = path.length in 1..4096 && Charsets.UTF_8.newEncoder().canEncode(path) &&
    path.none { it.isISOControl() || it == '\\' } && path.split('/').all {
        it.isNotEmpty() && it != "." && it != ".." && !it.equals(".git", ignoreCase = true)
    }

private fun under(folder: String, path: String) = folder == path || folder.startsWith("$path/")

internal fun selectedSubmodule(
    parentUrl: String,
    parentBranch: String,
    parentTip: String,
    folder: String,
    entries: List<TreeEntry>,
    read: (TreeEntry, Int) -> ByteArray?,
): Submodule? {
    if (folder.isEmpty()) return null
    require(validPath(folder))
    val links = entries.filter { under(folder, it.path) }
    if (links.isEmpty()) return null
    val link = requireNotNull(links.singleOrNull())
    require(link.mode == FileMode.GITLINK.bits && validId(link.blobId))
    require(validId(parentTip) && validBranch(parentBranch))
    val file = requireNotNull(entries.singleOrNull { it.path == MODULES })
    require(regularMode(file.mode))
    val bytes = requireNotNull(read(file, MAX_CONFIG))
    require(bytes.size <= MAX_CONFIG && Publishers.blobId(bytes) == file.blobId)
    val (address, declared) = mapping(bytes, link.path)
    val branch = if (declared == ".") parentBranch else declared
    require(branch == null || validBranch(branch))
    return Submodule(parentUrl, parentBranch, parentTip, file, link.path, link.blobId,
        resolveChild(parentUrl, address), branch)
}

private fun validId(id: String) = id.length == 40 && id.all { it in '0'..'9' || it in 'a'..'f' } && id.any { it != '0' }

private fun mapping(bytes: ByteArray, path: String): Pair<String, String?> {
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("Invalid submodule text")
    }
    require('\u0000' !in text)
    // An in-memory Config has no filesystem or inherited settings. Never interpret update commands.
    val config = try {
        Config().apply { fromText(text) }
    } catch (_: ConfigInvalidException) {
        throw IllegalArgumentException("Invalid submodule configuration")
    }
    // Config combines repeated sections. Refuse them even when each section supplies different keys.
    val sections = config.getSubsections("submodule")
    val headers = text.lineSequence().map { it.trimStart() }.count { it.startsWith("[submodule", ignoreCase = true) }
    require(sections.size in 1..256 && headers == sections.size)
    val paths = mutableSetOf<String>()
    var selected: Pair<String, String?>? = null
    for (name in sections) {
        fun values(key: String) = config.getStringList("submodule", name, key)
        val current = requireNotNull(values("path").singleOrNull())
        require(name.isNotEmpty() && validPath(current) && paths.add(current))
        val url = requireNotNull(values("url").singleOrNull())
        val branches = values("branch")
        require(url.isNotBlank() && branches.size <= 1)
        if (current == path) selected = url to branches.singleOrNull()
    }
    return requireNotNull(selected)
}

// Compare repository names conservatively across protocol, port, user and .git aliases.
private fun repositoryKey(url: String): Pair<String, String> {
    require(url.length in 1..8192)
    val parsed = if (url.startsWith("git://")) "https" + url.removePrefix("git") else url
    val uri = requireNotNull(parseTransportAddress(parsed, allowHttp = false))
    val path = uri.path.removePrefix("/").removeSuffix("/")
    require(validPath(path) && !path.startsWith("~") && !path.startsWith("-"))
    return uri.host.lowercase() to path.removeSuffix(".git")
}

private fun resolveChild(parent: String, value: String): String {
    require(value.length in 1..8192)
    val origin = repositoryKey(parent)
    val child = if (value.startsWith("./") || value.startsWith("../")) {
        // Git treats the repository itself as a directory. Retain the scp colon and any root slash.
        val base = parent.trimEnd('/')
        val root = if ("://" in base) base.indexOf('/', base.indexOf("://") + 3) + 1
            else base.indexOf(':') + 1 + if (base.substringAfter(':').startsWith('/')) 1 else 0
        val parts = base.substring(root).split('/').toMutableList()
        var suffix = value.removeSuffix("/")
        while (suffix.startsWith("../") || suffix.startsWith("./")) {
            if (suffix.startsWith("../")) {
                require(parts.isNotEmpty())
                parts.removeAt(parts.lastIndex)
            }
            suffix = suffix.substringAfter('/')
        }
        require(validPath(suffix))
        base.substring(0, root) + (parts + suffix).joinToString("/")
    } else value
    require(repositoryKey(child) != origin)
    return child
}
