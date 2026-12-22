package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEditor
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.dircache.InvalidPathException
import org.eclipse.jgit.errors.LargeObjectException
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.ObjectReader
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.util.IO
import java.io.IOException
import java.io.InputStream

private data class TreeValue(val id: ObjectId, val mode: FileMode)

private fun entryAt(reader: ObjectReader, tree: ObjectId, path: String): TreeValue? {
    // JGit trims trailing slashes and substitutes '?' for unpaired surrogates.
    if (path.isEmpty() || path.endsWith('/') || !Charsets.UTF_8.newEncoder().canEncode(path)) return null
    return TreeWalk.forPath(reader, path, tree)?.use { TreeValue(it.getObjectId(0), it.getFileMode(0)) }
}

internal fun blobAt(reader: ObjectReader, tree: ObjectId, path: String): ObjectId? =
    entryAt(reader, tree, path)?.takeIf { it.mode.objectType == Constants.OBJ_BLOB }?.id

internal fun readBlob(reader: ObjectReader, path: String, id: ObjectId): ByteArray = try {
    val loader = reader.open(id, Constants.OBJ_BLOB)
    if (!loader.isLarge) loader.getBytes(Int.MAX_VALUE) else loader.openStream().use { input ->
        val size = input.size
        if (size !in 0..Int.MAX_VALUE.toLong()) throw LargeObjectException.ExceedsByteArrayLimit()
        val bytes = try {
            ByteArray(size.toInt())
        } catch (e: OutOfMemoryError) {
            throw LargeObjectException.OutOfMemory(e)
        }
        IO.readFully(input, bytes, 0, bytes.size)
        bytes
    }
} catch (_: MissingObjectException) {
    throw GitError.NotLocal(path)
} catch (e: LargeObjectException) {
    throw GitError.Unexpected(e)
}

private fun Change.touchedPaths(): Set<String> = writes.keys + deletes

private fun parentPaths(path: String): Sequence<String> = sequence {
    var slash = path.indexOf('/')
    while (slash >= 0) {
        yield(path.substring(0, slash))
        slash = path.indexOf('/', slash + 1)
    }
}

internal fun regularMode(mode: Int) = mode == FileMode.REGULAR_FILE.bits || mode == FileMode.EXECUTABLE_FILE.bits

internal fun validateWritePaths(change: Change) {
    require(change.expectedModes.all { (path, mode) -> change.expect[path] != null && regularMode(mode) })
    require(change.writeModes.all { (path, mode) -> path in change.writes && regularMode(mode) })
    val ordinary = change.touchedPaths()
    val links = change.gitlinks.map { it.module.path }
    if (links.isNotEmpty()) {
        require(links.distinct().size == links.size && links.none { it in ordinary || it in change.expect })
        require(ordinary.none { it == MODULES || it.startsWith("$MODULES/") })
    }
    val paths = ordinary + links
    require(change.requireRegular.all { change.expect[it] != null }) { "missing expected blob for reused file" }
    val encoder = Charsets.UTF_8.newEncoder()
    for (path in paths + change.expect.keys) {
        require(encoder.canEncode(path)) { "invalid Unicode in Git path" }
    }
    for (path in paths) {
        DirCacheEntry(path) // Check the Git path, even for a delete of an absent file.
        require(parentPaths(path).none { it in paths }) { "a change touches a file and a path inside it" }
    }
}

internal sealed interface CommitBatch {
    data class Stale(val result: PublishResult.Stale) : CommitBatch
    data class Built(val tip: ObjectId, val commits: List<PreparedCommit>) : CommitBatch
}

internal fun buildCommitBatch(repo: Repository, base: ObjectId, changes: List<Change>, author: Identity): CommitBatch =
    repo.newObjectInserter().use { ins ->
        ins.newReader().use { reader ->
            var tree = RevWalk(reader).use { it.parseCommit(base).tree.copy() }
            var parent = base
            val commits = ArrayList<PreparedCommit>(changes.size)
            val seed = checkedSeed(reader, tree)
            for ((i, change) in changes.withIndex()) {
                staleChange(reader, tree, i, change)?.let { return CommitBatch.Stale(it) }
                val index = if (i == 0) seed else seedIndex(reader, tree)
                applyChange(index, ins, change)
                tree = index.writeTree(ins)
                val who = PersonIdent(author.name, author.email, change.time.toInstant(), change.time.offset)
                val id = ins.insert(CommitBuilder().apply {
                    setTreeId(tree)
                    setParentId(parent)
                    setAuthor(who)
                    setCommitter(who)
                    setMessage(change.message)
                })
                val writes = (change.writes.keys + change.gitlinks.map { it.module.path }).map { path ->
                    val entry = checkNotNull(index.getEntry(path))
                    TreeEntry(path, entry.objectId.name(), entry.fileMode.bits)
                }
                commits += PreparedCommit(parent.name(), id.name(), author, change.time, change.message, writes,
                    change.deletes.filterNot(change.writes::containsKey))
                parent = id
            }
            ins.flush()
            CommitBatch.Built(parent, commits)
        }
    }

private fun staleChange(reader: ObjectReader, tree: ObjectId, index: Int, change: Change): PublishResult.Stale? {
    for (update in change.gitlinks) {
        val module = update.module
        val file = entryAt(reader, tree, MODULES)
        if (file?.id?.name() != module.modules.blobId || file.mode.bits != module.modules.mode)
            return PublishResult.Stale(index, MODULES, file?.id?.name())
        val link = entryAt(reader, tree, module.path)
        if (link?.mode != FileMode.GITLINK || link.id.name() != module.pin)
            return PublishResult.Stale(index, module.path, link?.id?.name())
    }
    for ((path, expected) in change.expect) {
        val entry = entryAt(reader, tree, path)
        val actual = entry?.id?.name()
        val mode = change.expectedModes[path]
        if (actual != expected || (mode != null && entry?.mode?.bits != mode) ||
            (path in change.requireRegular && entry?.mode != FileMode.REGULAR_FILE)) {
            return PublishResult.Stale(index, path, actual)
        }
    }
    for (path in change.touchedPaths()) {
        for (parent in parentPaths(path)) {
            val entry = entryAt(reader, tree, parent) ?: break
            if (entry.mode != FileMode.TREE) return PublishResult.Stale(index, parent, entry.id.name())
        }
        val entry = entryAt(reader, tree, path) ?: continue
        if (entry.mode == FileMode.TREE || entry.mode == FileMode.GITLINK) {
            return PublishResult.Stale(index, path, entry.id.name())
        }
    }
    return null
}

private fun seedIndex(reader: ObjectReader, tree: ObjectId): DirCache = DirCache.newInCore().apply {
    builder().apply {
        addTree(ByteArray(0), 0, reader, tree)
        finish()
    }
}

private fun checkedSeed(reader: ObjectReader, tree: ObjectId): DirCache {
    val index = try {
        seedIndex(reader, tree)
    } catch (e: InvalidPathException) {
        throw IOException("the base tree cannot be rebuilt from the index", e)
    } catch (e: IllegalStateException) {
        // DirCacheBuilder rejects duplicate and conflicting entries while finishing the seed.
        throw IOException("the base tree cannot be rebuilt from the index", e)
    }
    // DirCache.writeTree calls insert(), which the stock Formatter does not implement.
    val rebuilt = object : ObjectInserter.Formatter() {
        override fun insert(type: Int, data: ByteArray, offset: Int, length: Int): ObjectId =
            idFor(type, data, offset, length)

        override fun insert(type: Int, length: Long, input: InputStream): ObjectId = idFor(type, length, input)
    }.use { index.writeTree(it) }
    if (rebuilt != tree) throw IOException("the base tree cannot be rebuilt from the index")
    return index
}

private fun applyChange(index: DirCache, ins: ObjectInserter, change: Change) {
    val editor = index.editor()
    for (path in change.deletes) {
        if (path !in change.writes) editor.add(DirCacheEditor.DeletePath(path))
    }
    for ((path, bytes) in change.writes) {
        val id = ins.insert(Constants.OBJ_BLOB, bytes)
        editor.add(object : DirCacheEditor.PathEdit(path) {
            override fun apply(entry: DirCacheEntry) {
                val mode = change.writeModes[path]
                if (mode != null) {
                    entry.fileMode = FileMode.fromBits(mode)
                } else if (entry.fileMode != FileMode.REGULAR_FILE && entry.fileMode != FileMode.EXECUTABLE_FILE) {
                    entry.fileMode = FileMode.REGULAR_FILE
                }
                entry.setObjectId(id)
            }
        }.apply { setReplace(false) })
    }
    for (update in change.gitlinks) {
        editor.add(object : DirCacheEditor.PathEdit(update.module.path) {
            override fun apply(entry: DirCacheEntry) {
                check(entry.fileMode == FileMode.GITLINK && entry.objectId.name() == update.module.pin)
                entry.setObjectId(ObjectId.fromString(update.commit))
            }
        }.apply { setReplace(false) })
    }
    editor.finish()
}
