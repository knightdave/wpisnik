package pl.rycerz.wpisnik.core.git

/** Bytes for the Git tree, plus the original object to upload before building the commit, if any. */
class PhotoWrite internal constructor(val bytes: ByteArray, val upload: ByteArray? = null) {
    val blob = Publishers.blobId(bytes)
}

/** An explicit retry can outlive a rule change. Recognise only the exact pointer for these verified bytes. */
fun uploadedPhotoBlob(bytes: ByteArray): String? =
    LfsPointer.forUpload(bytes)?.let { Publishers.blobId(it.bytes()) }

/** The outbox calls this after choosing final paths. Only verified copies from this repository may reuse a pointer. */
fun Publisher.planPhotos(
    tree: Map<String, TreeEntry>,
    photos: Map<String, ByteArray>,
    sameRepositoryCopies: Set<String>,
    beforeFetch: () -> Unit,
): Map<String, PhotoWrite> {
    if (photos.isEmpty()) return emptyMap()
    val tracked = try {
        lfsPhotos(photos.keys, tree) { entry, limit -> readPolicy(entry, limit, beforeFetch) }
    } catch (_: InvalidAttributes) {
        throw LfsFailure(LfsProblem.Invalid)
    }
    return photos.mapValues { (path, bytes) ->
        when {
            LfsPointer.parse(bytes) != null -> {
                validLfs(path in sameRepositoryCopies && path in tracked)
                PhotoWrite(bytes)
            }
            path !in tracked || bytes.isEmpty() -> PhotoWrite(bytes)
            else -> PhotoWrite(checkNotNull(LfsPointer.forUpload(bytes)).bytes(), bytes)
        }
    }
}

internal fun Publisher.readPolicy(entry: TreeEntry, limit: Int, beforeFetch: () -> Unit): ByteArray {
    validLfs(regularMode(entry.mode))
    val bytes = readLocal(entry, limit) ?: run {
        beforeFetch()
        fetchBlob(entry, limit) ?: throw LfsFailure(LfsProblem.Invalid)
    }
    validLfs(bytes.size <= limit && Publishers.blobId(bytes) == entry.blobId)
    return bytes
}
