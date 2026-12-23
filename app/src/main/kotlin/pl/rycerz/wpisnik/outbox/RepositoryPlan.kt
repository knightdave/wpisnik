package pl.rycerz.wpisnik.outbox

import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.isObjectId
import pl.rycerz.wpisnik.data.ChildRepository
import java.security.MessageDigest
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME

/** Only site-relative paths and the last confirmed step are exposed on Home. */
data class FolderProgress(
    val roots: List<String>,
    val updated: Boolean,
    val problem: FolderProblem? = null,
    internal val revision: Any? = null,
)

/** Only the exact row which led to the successful repair can be retried. */
data class FolderRepair internal constructor(
    val id: String,
    val destination: Destination,
    val reason: Attention,
    val root: String?,
    internal val revision: Any,
)

@Serializable
data class FolderProblem(
    val root: String? = null,
    val cause: Cause? = null,
    // The local download that failed. A replacement can offer Retry without another sign-in.
    internal val generation: String? = null,
) {
    enum class Cause { Version, Destination, Files, MissingBranch }
}

/** A change belongs to the confirmed branch, even if the user later reconfigures the same folder.
 * Pins may advance while the item waits. Reconnecting can explicitly confirm a replacement
 * host key. The active folder's key and trust store are both checked on every connection. */
@Serializable
internal data class RepositoryTarget(val root: String, val binding: String)

internal fun targetsFor(children: List<ChildRepository>, path: String, files: List<FileRecord>,
    change: PostChange?): List<RepositoryTarget> =
    children.filter { child ->
        child.contains(path) || files.any { child.contains(it.path) } ||
            change?.retained.orEmpty().any { child.contains(it.path) } ||
            change?.required.orEmpty().any(child::contains)
    }.sortedWith(compareBy({ it.contains(path) }, { it.path })).map { child ->
        RepositoryTarget(child.path, digest {
            field("folder-v1")
            field(child.path)
            field(child.declaredUrl)
            field(child.declaredBranch.orEmpty())
            field(child.address)
            // Reconnecting can name the same branch that HEAD selected on first use.
            field(child.branch)
        })
    }

@Serializable
internal data class RepositoryStep(val base: String, val result: String) {
    val changed get() = base != result
    fun valid() = isObjectId(base) && isObjectId(result)
}

/** Steps follow the frozen target order. A reference or a reused photo can leave a pin unchanged.
 * A confirmation is a lower bound. After a crash the next push may also have landed. */
@Serializable
internal data class PairReceipt(
    val name: String,
    val email: String,
    val blobs: List<String>,
    val folders: List<RepositoryStep>,
    val confirmed: Int = 0,
    val parent: RepositoryStep? = null,
    val checksum: String = "",
    // A site-only change reused the old pins, and the site moved after an uncertain push.
    val siteMoved: Boolean = false,
) {
    val reservesSite get() = !siteMoved && parent != null && folders.none { it.changed }
    val author get() = Identity(name, email)

    fun follows(old: PairReceipt): Boolean =
        name == old.name && email == old.email && blobs == old.blobs && folders == old.folders &&
            confirmed in old.confirmed..old.confirmed + 1 &&
            (!old.siteMoved || siteMoved) && (!siteMoved || old.parent == parent) &&
            (old.parent == null || parent != null && (parent == old.parent || parent.base != old.parent.base))

    fun matches(mark: Attempt, destination: Destination, date: String, message: String,
        targets: List<RepositoryTarget>, files: List<FileRecord>): Boolean =
        folders.size == targets.size && folders.all { it.valid() } && confirmed in 0..folders.size &&
            (parent == null || confirmed == folders.size && parent.valid() && parent.changed) &&
            (!siteMoved || parent != null && folders.none { it.changed }) &&
            blobs.size == files.size && blobs.all(::isObjectId) && (blobs.isEmpty() || blobs.first() == mark.blob) &&
            checksum == proof(mark, destination, date, message, targets)

    fun proof(mark: Attempt, destination: Destination, date: String, message: String,
        targets: List<RepositoryTarget>): String = digest {
        field("paired-v1")
        field(destination.address)
        field(destination.branch)
        field(date)
        field(message)
        field(mark.base)
        field(mark.path)
        field(mark.blob)
        field(mark.manifest.orEmpty())
        field(name)
        field(email)
        field(blobs.size.toString())
        blobs.forEach(::field)
        field(confirmed.toString())
        field(targets.size.toString())
        targets.forEachIndexed { index, target ->
            field(target.root)
            field(target.binding)
            field(folders[index].base)
            field(folders[index].result)
        }
        field(parent?.base.orEmpty())
        field(parent?.result.orEmpty())
        if (siteMoved) field("site-moved")
    }
}

internal fun Claim.bindPair(base: String, receipt: PairReceipt): Attempt {
    val mark = attemptOn(base)
    val proof = receipt.proof(mark, destination, ISO_OFFSET_DATE_TIME.format(sentAt), message, targets)
    return mark.copy(pair = receipt.copy(checksum = proof))
}

internal fun digest(block: MessageDigest.() -> Unit): String =
    MessageDigest.getInstance("SHA-256").apply(block).digest().toHexString()

/** A stable field with its length first. No dependence on serialization defaults. */
internal fun MessageDigest.field(bytes: ByteArray) {
    update(bytes.size.toString().encodeToByteArray())
    update(0)
    update(bytes)
}

private fun MessageDigest.field(value: String) = field(value.encodeToByteArray(throwOnInvalidSequence = true))
