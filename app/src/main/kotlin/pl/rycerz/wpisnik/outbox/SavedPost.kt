package pl.rycerz.wpisnik.outbox

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.post.PostDraft

/** The words stay readable while a worker is checking the outcome. Only the displayed
 * revision may be retired, and never during the check. */
internal data class SavedPost(
    val id: String,
    val title: String,
    val destination: Destination,
    val path: String,
    val roots: List<String>,
    val draft: PostDraft,
    val editing: Editing?,
    val files: List<FileRecord>,
    val change: PostChange?,
    val savedAt: Long?,
    val sending: Boolean,
    val waiting: Boolean,
    val token: Any,
) {
    fun reserves(site: Destination?, filename: String) =
        destination == site && (path == filename || editing?.original?.path == filename)

    val canKeep get() = savedAt == null && !sending
    val deleting get() = change?.delete == true
}

/** The live receipt remains intact. These extra local blobs must survive payload pruning. */
@Serializable
internal data class Archive(val at: Long, val blobs: List<String>, val checksum: String) {
    companion object {
        fun create(id: String, receipt: PairReceipt, at: Long, blobs: List<String>): Archive {
            val text = listOf("archive-v1", id, receipt.checksum, at.toString()) + blobs
            val checksum = MessageDigest.getInstance("SHA-256")
                .digest(text.joinToString("\u0000").encodeToByteArray()).toHexString()
            return Archive(at, blobs.toList(), checksum)
        }
    }
}
