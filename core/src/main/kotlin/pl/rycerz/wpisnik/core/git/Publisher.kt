package pl.rycerz.wpisnik.core.git

import kotlinx.serialization.Serializable
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectInserter
import java.security.MessageDigest

/** How to reach one repository. */
data class RemoteSpec(val url: String, val branch: String?, val auth: Auth)   // branch null: the remote's HEAD

sealed interface Auth {
    /** An unencrypted OpenSSH private key file, in memory only. */
    class SshKey(val privateKey: ByteArray) : Auth
    class Password(val user: String, val secret: CharArray) : Auth
}

/** Asked for every host key a server presents. Return true to go on. */
fun interface HostKeyTrust { fun accept(offer: HostKeyOffer): Boolean }
data class HostKeyOffer(val host: String, val port: Int, val keyType: String, val fingerprint: String)  // "SHA256:..." as ssh-keygen -lf prints

@Serializable
data class Identity(val name: String, val email: String)
@Serializable
data class TreeEntry(val path: String, val blobId: String, val mode: Int) {   // mode as git stores it
    /** An ordinary file. An executable one is only [isFile]. */
    val isRegular get() = mode == REGULAR_FILE
    val isFile get() = regularMode(mode)
    /** A link to another repository, a submodule. */
    val isLink get() = mode == FileMode.GITLINK.bits
}
const val REGULAR_FILE = 0x81a4                                              // 100644 in octal

fun List<TreeEntry>.links(): List<String> = filter { it.isLink }.map { it.path }

private val objectId = Regex("[0-9a-f]{40}")
private val sha256Hex = Regex("[0-9a-f]{64}")
fun isObjectId(id: String) = objectId.matches(id)
fun isSha256(hash: String) = sha256Hex.matches(hash)
fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

class MissingRemoteBranch internal constructor() : java.io.IOException("Requested branch is unavailable")

data class CheckResult(val headBranch: String, val branches: List<String>, val canPush: Boolean, val filterSupported: Boolean)
data class SyncProgress(val receivedBytes: Long)                             // response bytes this sync call has consumed, counted where JGit reads the connection streams
data class SyncResult(val tip: String, val filtered: Boolean)

/** One commit. */
data class Change(
    val message: String,
    val writes: Map<String, ByteArray>,          // path to new content
    val deletes: Set<String>,
    val expect: Map<String, String?>,            // path to the blob id it must have at the tip; null means it must not exist
    val time: java.time.OffsetDateTime,          // author and commit time
    val requireRegular: Set<String> = emptySet(), // existing files reused by this commit, including after a rebuild
    val expectedTip: String? = null,             // the entire batch is valid only on this commit
    val expectedModes: Map<String, Int> = emptyMap(),
    val writeModes: Map<String, Int> = emptyMap(),
    val gitlinks: List<GitlinkUpdate> = emptyList(),
)

sealed interface PublishResult {
    /** The guarded batch was not pushed. Inspect the new tip before choosing any removals again. */
    data class Moved(val actualTip: String) : PublishResult
    /** pushes: the push attempts this call made, 1 to 3; 2 exactly when the first was rejected because the branch moved. */
    data class Done(val commits: List<String>, val tip: String, val pushes: Int) : PublishResult
    /** changes[index] does not apply because [path] is not what its expect says, or is a path conflict (then actualBlobId may be a tree or gitlink id). Nothing was pushed. */
    data class Stale(val index: Int, val path: String, val actualBlobId: String?) : PublishResult
}

interface Publisher : AutoCloseable {
    /** Connects, reads every branch, runs the filtered fetch, tests the push service. Changes nothing on the server. */
    fun check(): CheckResult
    fun check(transfer: GitTransfer): CheckResult {
        transfer.ensureActive()
        return check()
    }
    /** Depth 1 fetch of the branch with filter blob:limit=102400. Throws NoFilter when the server cannot filter and allowFullTip is false. */
    fun sync(allowFullTip: Boolean = false, progress: (SyncProgress) -> Unit = {}): SyncResult
    /** The effective branch is the one the writer saw when approving this transfer. */
    fun sync(transfer: GitTransfer, expectedBranch: String, allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult {
        transfer.ensureActive()
        // A publisher that cannot check the approval against a branch must never download the full tip.
        if (allowFullTip) throw GitError.NoFilter()
        return sync(false, progress)
    }
    /** A saved full-tip choice only applies to the same pinned branch in this repository. */
    fun hasFullTipConsent(branch: String): Boolean = false
    /** Whether list can enumerate a local revision, including a revision containing no files. */
    fun hasLocalTip(): Boolean = true
    /** The branch this repository syncs, as stored by its first sync; null before it. The default is for test fakes. */
    fun syncedBranch(): String? = null
    /** The commit the local tracking ref of the synced branch points at; null before the first sync. No network. */
    fun syncedTip(): String? = null
    /** Entries at the synced tip whose path starts with prefix. Empty before the first sync. */
    fun list(prefix: String = ""): List<TreeEntry>
    /** Content at the synced tip; null when the path does not exist; throws NotLocal when the filter left the blob out. */
    fun read(path: String): ByteArray?
    /** Downloads blobs the filter left out. */
    fun fetch(paths: List<String>): Map<String, ByteArray>
    /** Read a bounded regular blob without downloading it. Used to prove absence of media references. */
    fun readLocal(entry: TreeEntry, maxBytes: Int): ByteArray? =
        read(entry.path)?.takeIf { it.size <= maxBytes && Publishers.blobId(it) == entry.blobId }
    /** Read this exact regular blob even if the path has changed. Return null for invalid or oversized entries. */
    fun fetchBlob(entry: TreeEntry, maxBytes: Int): ByteArray? = null
    /** Resolve a folder at one synced parent revision, without fetching or opening a child. */
    fun submodule(expectedTip: String, folder: String): Submodule? =
        throw UnsupportedOperationException("This publisher cannot inspect submodules")
    /** Cache only the version named by the parent. Never move the child's tracking branch. */
    fun cachePin(destination: ChildDestination, transfer: GitTransfer) {
        throw UnsupportedOperationException("This publisher cannot load a pinned commit")
    }
    /** Confirm a known commit at the synced child tip after publishing or recovering it. */
    fun confirmGitlink(destination: ChildDestination, expectedCommit: String): GitlinkUpdate =
        throw UnsupportedOperationException("This publisher cannot verify a child commit")
    /** Complete the batch and every requested transfer and verification before preparing a push. */
    fun uploadPhotos(
        expectedTip: String, photos: Collection<ByteArray>, access: LfsAccess, transfer: GitTransfer,
        remainingMillis: Long,
    ): Unit = throw LfsFailure(LfsProblem.Missing)
    /** Build against a single explicit tip without contacting the server or moving a ref. */
    fun prepare(changes: List<Change>, author: Identity): Preparation =
        throw UnsupportedOperationException("This publisher cannot prepare a push")
    /** One commit per change on top of the synced tip, one push. On a rejected push: sync, check every expect again, rebuild, at most three rounds. */
    fun publish(changes: List<Change>, author: Identity): PublishResult
}

object Publishers {
    /** dir is the bare repository's directory in app storage; it is created when missing. Throws IllegalStateException, changing
     *  nothing, when dir caches another url or branch, holds a half-made repository or stores no remote.origin.url: the caller opens
     *  a new directory. Throws IllegalArgumentException, before touching dir, for an http(s) URL with user info, query or fragment,
     *  an ssh URL with a password, an empty explicit branch, or a scheme the auth does not fit. */
    fun open(dir: java.io.File, remote: RemoteSpec, trust: HostKeyTrust): Publisher =
        JGitPublisher(dir, remote, trust)
    /** The git blob id (40 hex characters) of content, computed without a repository. */
    fun blobId(content: ByteArray): String =
        ObjectInserter.Formatter().idFor(Constants.OBJ_BLOB, content).name()
}
