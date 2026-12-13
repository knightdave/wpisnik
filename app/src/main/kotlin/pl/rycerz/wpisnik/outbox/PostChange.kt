package pl.rycerz.wpisnik.outbox

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostEdit
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.core.post.PostUpdate
import pl.rycerz.wpisnik.core.post.StripPhoto

/** The original filename stays reserved even when an edit goes back to Unfinished. */
@Serializable
internal data class Editing(
    val revision: String,
    val destination: Destination,
    val original: TreeEntry,
    val strip: List<StripPhoto>,
) {
    fun matches(base: Revision): Boolean = destination == base.destination && original == base.post.entry &&
        strip.all { it.original in base.post.photos.indices }

    fun valid() = RevisionStore.validId(revision) && destination.address.isNotBlank() &&
        destination.branch.isNotBlank() && original.isRegularSource() && strip.size <= PostPhotos.LIMIT &&
        strip.all { it.original in 0 until PostPhotos.LIMIT } && strip.distinctBy { it.original }.size == strip.size
}

/**
 * The removals are candidates only. A send must prove each absence safe against its exact tip
 * and record the selected subset before pushing. Identity includes the regular file's mode.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class PostChange(
    val original: TreeEntry,
    val delete: Boolean,
    val retained: List<TreeEntry>,
    val removals: List<TreeEntry>,
    val required: List<String>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val overwrite: TreeEntry? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val asNew: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val copied: List<TreeEntry> = emptyList(),
) {
    val expected: TreeEntry get() = overwrite ?: original

    fun valid(files: List<FileRecord>): Boolean {
        if (overwrite != null && (delete || removals.isNotEmpty() ||
                overwrite.path != original.path || !overwrite.isRegularSource())) return false
        if (delete && (retained.isNotEmpty() || required.isNotEmpty() || files.isNotEmpty())) return false
        val paths = hashSetOf(original.path)
        if (asNew) {
            if (delete || overwrite != null || removals.isNotEmpty() || required.isNotEmpty()) return false
            if (files.isEmpty() || !paths.add(files.first().path)) return false
            if (copied.any { !it.isRegularSource() || !paths.add(it.path) }) return false
        } else if (copied.isNotEmpty() || !delete && files.firstOrNull()?.path != original.path) return false
        for (file in files.drop(1)) if (!paths.add(file.path)) return false
        for (entry in retained + removals) {
            if (!entry.isRegularSource() || !paths.add(entry.path)) return false
        }
        return required.all { isSafePath(it) && paths.add(it) }
    }

    /** Sorted indices keep even a long list of paths out of the attempt mark. */
    fun selected(paths: Set<String>): List<Int> {
        val indices = removals.indices.filter { removals[it].path in paths }
        require(indices.size == paths.size)
        return indices
    }
}

internal fun Revision.change(edit: PostEdit, delete: Boolean, used: Set<String>): Pair<PostChange, PostUpdate?>? {
    val update = if (delete) null else post.render(edit, used) ?: return null
    val retained = update?.retained.orEmpty()
    val removed = update?.removed ?: post.references
    // An existing broken link is ordinary source. A new reference needs a real file on the server.
    val change = PostChange(post.entry, delete, images.filter { it.path in retained },
        images.filter { it.path in removed }, (retained - post.references).sorted())
    return change to update
}

private val blob = Regex("[0-9a-f]{40}")
private fun TreeEntry.isRegularSource() = (mode == 0x81a4 || mode == 0x81ed) &&
    blob.matches(blobId) && isSafePath(path)
