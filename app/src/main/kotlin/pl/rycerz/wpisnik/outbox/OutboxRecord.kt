package pl.rycerz.wpisnik.outbox

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.git.isObjectId
import pl.rycerz.wpisnik.core.git.sha256
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.PostFiles
import java.io.IOException
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME

@Serializable
internal data class OutboxRecord(
    val version: Int,
    val id: String,
    val seq: Long,
    val draft: PostDraft,
    val queued: QueuedRecord?,
    val attention: Attention?,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val editing: Editing? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val archive: Archive? = null,
) {
    @kotlinx.serialization.Transient val token: Any = Any()
}

@Serializable
internal data class QueuedRecord(
    val title: String,
    val layout: PostFile.Layout,
    val renderedPath: String,
    val path: String,
    val sentAt: String,
    val message: String,
    val destination: Destination,
    val draftRule: DraftRule?,
    val files: List<FileRecord>,
    val attempt: Attempt?,
    val failures: Int,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val change: PostChange? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val dueAt: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targets: List<RepositoryTarget> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val folderProblem: FolderProblem? = null,
)

@Serializable
internal data class FileRecord(val path: String, val blob: String,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val photo: PhotoRecord? = null)

@Serializable
internal data class PhotoRecord(val sha256: String, val url: String) {
    val beside: Boolean get() = !url.startsWith('/')
}

internal const val VERSION = 1
internal const val EDIT_VERSION = 2
// Earlier readers ignore unknown fields. Only a new version stops them sending a scheduled post immediately.
internal const val SCHEDULED_VERSION = 3
// A reader that ignores new fields must never substitute raw media or lose a chosen time.
private const val GUARDED_VERSION = 4
private const val GUARDED_SCHEDULED_VERSION = 5
private const val PAIR_VERSION = 6
private const val PAIR_SCHEDULED_VERSION = 7
internal const val ARCHIVE_VERSION = 8
internal fun guardedVersion(queue: QueuedRecord) = when {
    queue.targets.isNotEmpty() -> if (queue.dueAt == null) PAIR_VERSION else PAIR_SCHEDULED_VERSION
    queue.dueAt == null -> GUARDED_VERSION
    else -> GUARDED_SCHEDULED_VERSION
}
internal const val MAX_RECORD_BYTES = 1L shl 20
// An archive can also list locally retained photos even when the last live update filled the record.
internal const val MAX_ARCHIVE_BYTES = 2 * MAX_RECORD_BYTES
/** Room a record keeps when it is created or queued, so that every later transition still fits. */
// Enough: a path copy is at most 6 KiB, so the mark, an attention with a path or a 12 KiB refusal, and a rename fit together.
internal const val RECORD_HEADROOM_BYTES = 64L * 1024
internal const val NEW_RECORD_LIMIT = MAX_RECORD_BYTES - RECORD_HEADROOM_BYTES
/** The longest path, file path or mark path a record may hold, in UTF-16 units. */
private const val MAX_PATH_UNITS = 2048
/** The longest rendered path or folder a record may hold: a name allocated from it stays far below [MAX_PATH_UNITS]. */
internal const val MAX_RENDERED_UNITS = MAX_PATH_UNITS / 2
internal val recordJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }
internal val idPattern = Regex("[0-9a-f]{16}")
internal fun parseSentAt(text: String): OffsetDateTime = OffsetDateTime.parse(text, ISO_OFFSET_DATE_TIME)

/**
 * The bytes of [record], or null when it would not read back (it breaks rule 3 or is not valid text) or is longer than
 * [limit]: 1 MiB, or [NEW_RECORD_LIMIT] when it is created or queued.
 */
internal fun encodeRecord(record: OutboxRecord, limit: Long): ByteArray? {
    if (!record.isReadable()) return null
    val bytes = try {
        recordJson.encodeToString(record).encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: IOException) {
        return null
    }
    return bytes.takeIf { it.size <= limit }
}

/**
 * Rule 3, with the repository root allowed as layout folder (an empty `layout.folder`). `renderedPath` and
 * `layout.folder` are at most [MAX_RENDERED_UNITS] units; `path`, `files[].path` and `attempt.path` at most
 * [MAX_PATH_UNITS]. A draft has no attention; an attempt mark names a 40 hex base and the item's path and first blob.
 */
internal fun OutboxRecord.isReadable(): Boolean {
    if (!idPattern.matches(id) || seq < 1) return false
    val scheduled = queued?.dueAt != null
    if (archive != null || version == ARCHIVE_VERSION) {
        val receipt = queued?.attempt?.pair ?: return false
        val originals = queued.change?.let { it.retained + it.removals + it.copied }.orEmpty()
            .mapTo(hashSetOf()) { it.blobId }
        if (version != ARCHIVE_VERSION || archive == null || archive.blobs.any { !originals.remove(it) } ||
            archive != Archive.create(id, receipt, archive.at, archive.blobs)) return false
    }
    val guarded = queued != null && (version == guardedVersion(queued) || archive != null)
    if (!guarded && (queued?.attempt?.prepared != null || !queued?.targets.isNullOrEmpty())) return false
    if (scheduled) {
        if ((!guarded && version != SCHEDULED_VERSION) || editing != null || draft.draft || draft.awaitingSetup ||
            queued.draftRule != null || queued.dueAt != queued.sentAt) return false
    } else if (editing == null) {
        if (!guarded && version != VERSION) return false
    } else {
        if ((!guarded && version != EDIT_VERSION) || !editing.valid() || draft.awaitingSetup ||
            editing.strip.size + draft.photos.size > PostPhotos.LIMIT) return false
    }
    if (draft.photos.size > PostPhotos.LIMIT || draft.photos.any { !PostPhotos.valid(it) }) return false
    val q = queued ?: return attention == null
    if (attention is Attention.PhotoUpload && attention.request != null) {
        if (!attention.request.valid() || attention.problem != LfsProblem.Consent &&
            (attention.problem != LfsProblem.Access || attention.request.origin != attention.request.service)) return false
    }
    if (editing == null) {
        if (q.change != null) return false
    } else {
        val change = q.change ?: return false
        if (editing.destination != q.destination || editing.original != change.original ||
            !change.asNew && (q.path != editing.original.path || q.path != q.renderedPath) || !change.valid(q.files)) return false
    }
    if (q.change?.delete != true &&
        (q.files.size !in 1..PostPhotos.LIMIT + 1 || q.files[0].path != q.path || q.files[0].photo != null)) return false
    if (q.files.map { it.path }.distinct().size != q.files.size) return false
    val copies = q.change?.copied.orEmpty().toMutableList()
    for (entry in q.files.drop(1)) {
        val photo = entry.photo ?: return false
        val copied = copies.firstOrNull {
            it.blobId == entry.blob && relocated(it, requireNotNull(q.change).original) == photo.url
        }
        if (copied != null) {
            if (!photo.beside) return false
            copies.remove(copied)
        } else if (draft.photos.none { it.sha256 == photo.sha256 } || photo.beside && '/' in photo.url) return false
        if (photo.beside && entry.path != PostFiles.join(q.path.substringBeforeLast('/', ""), photo.url)) return false
    }
    if (copies.isNotEmpty()) return false
    if (q.files.any { !isObjectId(it.blob) }) return false
    if (q.targets.any { !isSafePath(it.root) || it.binding.length != 64 } ||
        q.targets.distinctBy { it.root }.size != q.targets.size) return false
    if (q.folderProblem?.root != null && q.targets.none { it.root == q.folderProblem.root }) return false
    if (q.attempt != null && !q.attempt.fits(q)) return false
    val paths = listOf(q.path, q.renderedPath) + q.files.map { it.path }
    if (!paths.all(::isSafePath) || (q.layout.folder.isNotEmpty() && !isSafePath(q.layout.folder))) return false
    if (editing == null && (q.renderedPath.length > MAX_RENDERED_UNITS || q.layout.folder.length > MAX_RENDERED_UNITS))
        return false
    return try {
        val date = parseSentAt(q.sentAt)
        !scheduled || date.year in 1..9999 && ISO_OFFSET_DATE_TIME.format(date) == q.dueAt
    } catch (_: DateTimeException) {
        false
    }
}

internal fun relocated(image: TreeEntry, original: TreeEntry): String? {
    val directory = PostFiles.prefix(original.path.substringBeforeLast('/', ""))
    if (!image.path.startsWith(directory)) return null
    return image.path.removePrefix(directory).takeIf { isSafePath(it) }
}

// The files are ordered and safe paths cannot contain NUL. Keep the legacy mark for a text-only post.
internal fun manifest(files: List<FileRecord>, change: PostChange?, removals: List<Int>, dueAt: String?): String? {
    if (files.size == 1 && change == null && dueAt == null) return null
    val digest = MessageDigest.getInstance("SHA-256")
    if (dueAt != null) {
        digest.update("scheduled-v3\u0000$dueAt\u0000".encodeToByteArray())
    }
    if (change != null) {
        // The edit-v2 wire format must survive added fields and serializer changes.
        // NUL-terminated UTF-8 fields, decimal counts, modes and indices. Keep the legacy files below.
        fun field(value: String) {
            digest.update(value.encodeToByteArray())
            digest.update(0)
        }
        fun identity(entry: TreeEntry) {
            field(entry.path)
            field(entry.blobId)
            field(entry.mode.toString())
        }
        field("edit-v2")
        field(if (change.delete) "delete" else "update")
        identity(change.original)
        if (change.asNew) {
            field("copy")
            field(change.copied.size.toString())
            change.copied.forEach(::identity)
        }
        change.overwrite?.let {
            field("overwrite")
            identity(it)
        }
        field(change.retained.size.toString())
        change.retained.forEach(::identity)
        field(change.removals.size.toString())
        change.removals.forEach(::identity)
        field(change.required.size.toString())
        change.required.forEach(::field)
        field(removals.size.toString())
        removals.forEach { field(it.toString()) }
        field(files.size.toString())
    }
    for (file in files) {
        digest.update(file.path.encodeToByteArray())
        digest.update(0)
        digest.update(file.blob.encodeToByteArray())
    }
    return digest.digest().toHexString()
}

internal fun Attempt.fits(queued: QueuedRecord): Boolean {
    val change = queued.change
    if ((pair != null) != queued.targets.isNotEmpty()) return false
    if (pair != null && (prepared != null || removals.isNotEmpty() ||
            !pair.matches(this, queued.destination, queued.sentAt, queued.message, queued.targets, queued.files))) return false
    if (removals.isNotEmpty()) {
        if (change == null || removals.any { it !in change.removals.indices } ||
            removals.zipWithNext().any { (a, b) -> a >= b }) return false
    }
    return isObjectId(base) && path == queued.path &&
        blob == (queued.files.firstOrNull()?.blob ?: change?.original?.blobId) &&
        manifest == manifest(queued.files, change, removals, queued.dueAt).let { if (prepared == null) it else "v4:" + it.orEmpty() } &&
        (prepared == null || prepared.matches(this, queued.destination, queued.sentAt, queued.message, queued.files, change))
}

/** At most [MAX_PATH_UNITS] units, relative, without empty, "." or ".." segments, backslashes or control characters. */
internal fun isSafePath(path: String): Boolean = path.length <= MAX_PATH_UNITS &&
    path.none { it == '\\' || it.isISOControl() } && path.split('/').none { it.isEmpty() || it == "." || it == ".." }
