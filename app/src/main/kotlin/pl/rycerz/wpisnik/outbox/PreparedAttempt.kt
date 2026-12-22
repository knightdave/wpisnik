package pl.rycerz.wpisnik.outbox

import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PreparedCommit
import pl.rycerz.wpisnik.core.git.TreeEntry
import java.security.MessageDigest
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME

/**
 * The queue already stores the ordered paths, raw blobs, date, message and removal candidates.
 * Keep just the remaining inputs here. A clear bit means this commit reused the file.
 */
@Serializable
internal data class PreparedAttempt(
    val parent: String,
    val commit: String,
    val name: String,
    val email: String,
    val blobs: List<String>,
    val written: Int,
    val checksum: String,
) {
    val author: Identity get() = Identity(name, email)

    fun matches(mark: Attempt, destination: Destination, date: String, message: String, files: List<FileRecord>,
        change: PostChange?): Boolean {
        if (!objectId.matches(parent) || !objectId.matches(commit) || blobs.size != files.size ||
            written ushr files.size != 0 || !blobs.all(objectId::matches)) return false
        if (files.isNotEmpty() && (blobs[0] != mark.blob || written and 1 == 0)) return false
        return checksum == digest(mark, destination, date, message, files, change)
    }

    /** Stable, length-prefixed UTF-8 fields. No dependence on serialization defaults. */
    fun digest(mark: Attempt, destination: Destination, date: String, message: String,
        files: List<FileRecord>, change: PostChange?): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun field(s: String) {
            val bytes = s.encodeToByteArray()
            hash.update(bytes.size.toString().encodeToByteArray())
            hash.update(0)
            hash.update(bytes)
        }
        field("push-v4")
        field(destination.address)
        field(destination.branch)
        field(mark.base)
        field(mark.path)
        field(mark.blob)
        field(mark.manifest.orEmpty())
        field(parent)
        field(commit)
        field(name)
        field(email)
        field(date)
        field(message)
        field(written.toString())
        field(files.size.toString())
        files.forEachIndexed { index, file ->
            field(file.path)
            field(file.blob)
            field(file.mode(change).toString())
            field(blobs[index])
        }
        return hash.digest().toHexString()
    }
}

private val objectId = Regex("[0-9a-f]{40}")

private fun FileRecord.mode(change: PostChange?): Int =
    if (photo == null && change != null && !change.asNew) change.expected.mode else 0x81a4

internal fun Claim.bind(mark: Attempt, outputs: List<String>, prepared: PreparedCommit): Attempt {
    check(prepared.message == message && prepared.time == sentAt && outputs.size == files.size)
    val written = prepared.writes.associateBy { it.path }
    var mask = 0
    for ((index, file) in files.withIndex()) {
        val entry = written[file.path] ?: continue
        check(entry == TreeEntry(file.path, outputs[index], file.mode(change)))
        mask = mask or (1 shl index)
    }
    check(mask.countOneBits() == prepared.writes.size)
    val deleted = buildList {
        if (change?.delete == true) add(path)
        for (index in mark.removals) add(requireNotNull(change).removals[index].path)
    }
    check(deleted == prepared.deletes)
    val receipt = PreparedAttempt(prepared.parent, prepared.id, prepared.author.name, prepared.author.email,
        outputs, mask, "")
    val bound = mark.copy(manifest = "v4:" + mark.manifest.orEmpty())
    val checksum = receipt.digest(bound, destination, ISO_OFFSET_DATE_TIME.format(sentAt), message, files, change)
    return bound.copy(prepared = receipt.copy(checksum = checksum))
}
