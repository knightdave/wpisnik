package pl.rycerz.wpisnik.outbox

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostEdit
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.core.post.prepareCopy
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.PhotoRequest
import pl.rycerz.wpisnik.data.atomicWrite
import pl.rycerz.wpisnik.photos.PhotoImport
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME

/** Where a queued post goes: the remote address and the effective branch at Send. */
@Serializable
data class Destination(val address: String, val branch: String)

/**
 * One delivered item in the sent history: its path, where it went and when, in wall-clock milliseconds. Its age rule is
 * the history's one rule: the store keeps an entry, and Home marks its post, only while [freshAt] holds.
 */
@Serializable
data class SentEntry(val path: String, val destination: Destination, val at: Long) {
    /** Fresh at the wall-clock time [now]: not dated after it (as when the clock was moved back) and younger than a day. */
    // The age is checked from both sides: for a damaged time far in the past the subtraction wraps to a negative age.
    fun freshAt(now: Long): Boolean = at <= now && now - at in 0 until HISTORY_AGE_MILLIS

    /** The wall-clock time from which it is no longer fresh; until then it stays fresh, unless the clock is moved back. */
    fun expiresAt(): Long = at + HISTORY_AGE_MILLIS
}

sealed interface QueueResult {
    data class Queued(val path: String) : QueueResult
    data object NotADraft : QueueResult
    data object NoFreeName : QueueResult
    data object InvalidTime : QueueResult
    data object WriteFailed : QueueResult
}

/** The answer of [Outbox.edit]. Every answer but [Opened] leaves the store as it was. */
sealed interface EditResult {
    data class Opened(val draft: PostDraft) : EditResult   // the same id is Unfinished now (or already was)
    data object Claimed : EditResult                        // a run holds the item; nothing changed
    data object Attempted : EditResult                      // a push may have left the phone; nothing changed
    data object Uncertain : EditResult                      // never editable; nothing changed
    data object Gone : EditResult                           // unknown id
    data object WriteFailed : EditResult                    // nothing changed
}

data class OutboxItem(val id: String, val seq: Long, val draft: PostDraft, val queued: Queued?, val state: OutboxState,
    val editing: Boolean = false)

/** [attempted] is true while the record holds an attempt mark: a push of this item may have left the phone. */
data class Queued(val title: String, val path: String, val sentAt: OffsetDateTime, val message: String,
    val destination: Destination, val attempted: Boolean, val deleting: Boolean = false, val copying: Boolean = false,
    val dueAt: OffsetDateTime? = null, val folders: FolderProgress? = null)

sealed interface OutboxState {
    data object Unfinished : OutboxState
    /**
     * [undoUntil] is the Undo deadline on [Outbox.elapsed]. The store does not emit when it passes: the screen compares
     * it with [Outbox.elapsed] and redraws at that moment. [Outbox.undo] refuses from the deadline on.
     */
    /** [undoUntil] uses Outbox.elapsed(). Null means Undo is unavailable. */
    data class Waiting(val undoUntil: Long?, val behindFolder: Boolean = false) : OutboxState
    data object Sending : OutboxState
    data class NeedsAttention(val reason: Attention) : OutboxState
}

@Serializable
sealed interface Attention {                  // @SerialName values are the persisted "type"
    @Serializable @SerialName("key-not-on-server") data object KeyNotOnServer : Attention
    @Serializable @SerialName("sign-in-refused") data object SignInRefused : Attention
    @Serializable @SerialName("read-only") data object ReadOnly : Attention
    @Serializable @SerialName("key-changed") data class KeyChanged(val host: String, val port: Int) : Attention
        // HostKeyStore.mismatch(host, port) may be null or carry a null pinned key; the screen never pins implicitly
    @Serializable @SerialName("server-not-trusted") data object ServerNotTrusted : Attention
    @Serializable @SerialName("redirected") data class Redirected(val host: String?) : Attention
    @Serializable @SerialName("push-refused") data class PushRefused(val message: String) : Attention
    @Serializable @SerialName("stale") data class Stale(
        val path: String, val actualBlobId: String?, val photo: Boolean = false,
        // The post itself was found intact. A new copy cannot repair its broken image.
        val missingFromPost: Boolean = false,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER) val existing: Boolean = false,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER) val actualMode: Int? = null,
    ) : Attention
    @Serializable @SerialName("uncertain") data class Uncertain(val path: String) : Attention
    @Serializable @SerialName("other-destination") data object OtherDestination : Attention
    @Serializable @SerialName("draft-rule-changed") data object DraftRuleChanged : Attention
    @Serializable @SerialName("no-free-name") data object NoFreeName : Attention
    @Serializable @SerialName("no-filter") data object NoFilter : Attention
    @Serializable @SerialName("not-found") data object NotFound : Attention
    @Serializable @SerialName("key-unreadable") data object KeyUnreadable : Attention
    @Serializable @SerialName("no-author") data object NoAuthor : Attention
    @Serializable @SerialName("damaged") data object Damaged : Attention
    @Serializable @SerialName("failed") data object Failed : Attention
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable @SerialName("photo-upload") data class PhotoUpload(
        val problem: LfsProblem,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val request: PhotoRequest? = null,
    ) : Attention
}

/** A run's token: only the active run may claim, change or release items. */
internal class Run

internal fun List<String>.blocksPath(path: String): Boolean = any { path == it || path.startsWith("$it/") }

/** Written before a push: the tip it was built on ([base], 40 hex), and the item's path and first blob. */
@Serializable
internal data class Attempt(val base: String, val path: String, val blob: String,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val manifest: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val removals: List<Int> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val prepared: PreparedAttempt? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER) val pair: PairReceipt? = null)

internal class Payload(val path: String, val bytes: ByteArray, val blobId: String)

/** A queued item held by one run. [size] is the payload length measured when it was claimed. */
internal class Claim(val id: String, val layout: PostFile.Layout, val renderedPath: String, val path: String,
    val message: String, val sentAt: OffsetDateTime, val destination: Destination, val draftRule: DraftRule?,
    val attempt: Attempt?, val files: List<FileRecord>, val size: Long, val change: PostChange? = null,
    private val dueAt: String? = null, val targets: List<RepositoryTarget> = emptyList()) {
    val blob: String get() = files.firstOrNull()?.blob ?: requireNotNull(change).original.blobId
    val absent: Set<String> get() = buildSet {
        if (change?.delete == true) add(path)
        for (index in attempt?.removals.orEmpty()) add(requireNotNull(change).removals[index].path)
    }

    fun attemptOn(base: String, remove: Set<String> = emptySet()): Attempt {
        require(change != null || remove.isEmpty())
        val indices = change?.selected(remove).orEmpty()
        return Attempt(base, path, blob, manifest(files, change, indices, dueAt), indices)
    }
}

/**
 * Drafts and queued posts on disk: one record `<id>.json` per item and its payload files `<id>/<blobId>` in [dir].
 * Payloads are written before their record and removed after it, both through [atomicWrite]. A failed write leaves the
 * disk and [items] as they were. Records that cannot be read are kept with their payload directory and never touched.
 * Every change finishes on disk and in memory before [items] emits, so an observer that calls back sees a settled store.
 *
 * Durability: an attempt mark is followed by a sync of [dir] that must succeed before anything is published. Discard,
 * Undo, Edit, sent, attention (also Failed at the failure limit) and Damaged sync [dir] before the payload is removed and
 * the change is shown; a failed sync is ignored there. Drafts and queuing are not synced: a power cut within seconds may undo them.
 * The sent history (`sent.json`, see [sent]) is written by sent before the record's deletion and is not synced on its
 * own: the sync after the deletion covers it. A power cut or a failed write may lose it; that loses only the Sent mark,
 * never a post, and no failure of the history changes what sent answers or stops the store from opening.
 *
 * Size: a record is read and rewritten up to 1 MiB, but created or queued only up to 64 KiB less, so that every later
 * transition (the mark, a refusal message) still fits.
 *
 * One instance per process (it keeps the Undo grace periods and the claims); call it off the main thread.
 */
class Outbox internal constructor(private val dir: File, private val clock: () -> Long, private val newId: () -> String,
    private val files: OutboxFiles = DiskFiles, now: () -> Long = System::currentTimeMillis) {
    /** [elapsed] is a monotonic clock in nanoseconds; the Undo grace period runs on it, never on wall-clock time. */
    constructor(dir: File, elapsed: () -> Long) : this(dir, elapsed, ::randomId)

    /** As above; [now] is the wall clock in milliseconds for scheduled posts and the sent history. */
    constructor(dir: File, elapsed: () -> Long, now: () -> Long = System::currentTimeMillis) :
        this(dir, elapsed, ::randomId, DiskFiles, now)

    private val wallClock = now

    companion object {
        val UNDO_WINDOW: Duration = Duration.ofSeconds(5)
        val MIN_LEAD: Duration = Duration.ofMinutes(1)
    }

    private class Held(val run: Run, val size: Long)

    private val shown = MutableStateFlow<List<OutboxItem>>(emptyList())
    /**
     * Every readable item, ascending seq, emitted after every change. Nothing is emitted when an Undo deadline passes:
     * see [OutboxState.Waiting].
     */
    val items: StateFlow<List<OutboxItem>> = shown.asStateFlow()
    private val unreadableCount = MutableStateFlow(0)
    /** Entries named like a record that could not be read; they are kept with their payload folder. */
    val unreadable: StateFlow<Int> = unreadableCount.asStateFlow()
    private val history = MutableStateFlow<List<SentEntry>>(emptyList())
    /**
     * What this phone delivered in the last 24 hours, oldest first, one entry per path and destination: exactly the list
     * kept at the last read (at open) or the last successful write of `sent.json`. It is not updated by time passing; an observer drops entries
     * that age out by itself. A missing, unreadable or malformed history is empty.
     */
    val sent: StateFlow<List<SentEntry>> = history.asStateFlow()

    private val records = HashMap<String, OutboxRecord>()
    private val archives = HashMap<String, OutboxRecord>()
    private val readable = MutableStateFlow<Map<String, SavedPost>>(emptyMap())
    internal val posts = readable.asStateFlow()

    private fun retained() = records.values.asSequence() + archives.values.asSequence()

    @Synchronized
    internal fun reservedCopy(destination: Destination, path: String): String? =
        archives.values.firstOrNull {
            it.queued?.destination == destination && (it.queued.path == path || it.editing?.original?.path == path)
        }?.id

    /** A new post can already be visible in the folder while its site push is pending.
     * Reserve its chosen name as soon as the folder send enters the queue, through retirement. */
    @Synchronized
    internal fun reservedForCopy(destination: Destination, path: String): Boolean =
        reservedCopy(destination, path) != null || records.values.any { record ->
            val queued = record.queued
            queued != null && queued.destination == destination && queued.path == path && queued.targets.isNotEmpty()
        }

    /** One atomic record replacement stops all future retries. Its files and original receipt
     * retain their identities. An old callback cannot stop a later revision of this post. */
    @Synchronized
    internal fun keepCopy(shown: SavedPost, blobs: List<String>): Boolean {
        val record = records[shown.id] ?: return false
        if (!shown.canKeep || record.token !== shown.token || record.id in claims) return false
        val receipt = record.queued?.attempt?.pair ?: return false
        val archive = Archive.create(record.id, receipt, wallClock(), blobs)
        val saved = record.copy(version = ARCHIVE_VERSION, archive = archive)
        if (!writeRecord(saved, MAX_ARCHIVE_BYTES)) return false
        // The atomic rename succeeded. If directory sync is inconclusive prefer the
        // verified disk copy. A second read failure must never re-enable sending.
        val checked = if (files.sync(dir)) saved else readRecord(recordFile(record.id).toPath(), record.id)
        archives[record.id] = checked?.takeIf { it == saved } ?: saved
        records.remove(record.id)
        deadlines.remove(record.id)
        publish()
        return true
    }

    private var revision = 0L

    /** Even a draft created and discarded during a rebuild must invalidate its snapshot. */
    @Synchronized
    internal fun emptyRevision(): Long? =
        if (ensureListed() && unreadableCount.value == 0 && records.isEmpty()) revision else null

    @Synchronized
    internal fun whileEmpty(expected: Long, commit: () -> Boolean): Boolean =
        emptyRevision() == expected && commit()
    private data class Grace(val until: Long, val directDelete: Boolean)
    private val deadlines = HashMap<String, Grace>()          // grace periods, in memory only
    private val claims = HashMap<String, Held>()
    private var activeRun: Run? = null
    private var listed = false
    internal val photos = DraftPhotos(dir.toPath().resolve("photos"), files)
    internal val revisions = RevisionStore(dir.toPath().resolve("revisions"), files)

    init {
        synchronized(this) {
            listed = open(coldStart = true)
            publish()
        }
    }

    fun elapsed(): Long = clock()

    internal fun delayUntil(at: OffsetDateTime): Duration =
        Duration.between(wallTime(), at.toInstant())

    internal fun canSchedule(at: OffsetDateTime): Boolean =
        at.year in 1..9999 && delayUntil(at) >= MIN_LEAD

    /** A null [id] creates an Unfinished item; otherwise only an existing Unfinished item is rewritten. Null: not saved. */
    @Synchronized
    fun saveDraft(id: String?, draft: PostDraft): String? {
        // A missing file must not prevent saving text or removing another attachment.
        // Only previously acknowledged references can survive a failed file check.
        if (!photos.fits(draft.photos, records[id]?.draft?.photos.orEmpty())) return null
        val record = if (id == null) {
            if (!ensureListed()) return null
            OutboxRecord(VERSION, drawId() ?: return null, nextSeq(except = null), draft, queued = null, attention = null)
        } else {
            records[id]?.takeIf { it.queued == null && it.editing == null }?.copy(draft = draft) ?: return null
        }
        if (!writeRecord(record, NEW_RECORD_LIMIT)) return null
        records[record.id] = record
        publish()
        return record.id
    }

    /**
     * Moves the Unfinished item [id] to queued exactly once, at the first name free of [taken] and of the other items.
     * The grace period starts only after the record was written.
     */
    @Synchronized
    fun queue(id: String, draft: PostDraft, prepared: PostFile.Prepared, sentAt: OffsetDateTime,
        destination: Destination, taken: Collection<String>, scheduled: Boolean = false,
        unconnected: List<String> = emptyList(), children: List<ChildRepository> = emptyList()): QueueResult {
        if (!ensureListed()) return QueueResult.WriteFailed
        val current = records[id]?.takeIf { it.queued == null && it.editing == null && id !in claims }
            ?: return QueueResult.NotADraft
        if (scheduled && (draft.draft || draft.awaitingSetup || prepared.draftRule != null || !canSchedule(sentAt)))
            return QueueResult.InvalidTime
        // Rule 3 bounds what names are made from, whatever taken holds; the chosen name adds only a suffix.
        if (prepared.renderedPath.length > MAX_RENDERED_UNITS || prepared.layout.folder.length > MAX_RENDERED_UNITS) {
            return QueueResult.WriteFailed
        }
        val path = PostFile.freePath(prepared.layout, prepared.renderedPath, taken + reservedPaths(id))
            ?: return QueueResult.NoFreeName
        if (!photos.fits(draft.photos) || prepared.photos.size > PostPhotos.LIMIT) return QueueResult.WriteFailed
        return enqueue(current, draft, prepared, sentAt, destination, path, scheduled = scheduled, unconnected = unconnected, children = children)
    }

    @Synchronized
    internal fun editId(destination: Destination, path: String): String? =
        records.values.firstOrNull { it.editing?.destination == destination && it.editing.original.path == path }?.id

    @Synchronized
    internal fun saveEdit(id: String?, revision: String, edit: PostEdit): String? {
        if (!ensureListed()) return null
        val base = revisions.open(revision) ?: return null
        val editing = Editing(revision, base.destination, base.post.entry, edit.strip.toList())
        val draft = edit.draft
        if (!editing.matches(base) || draft.folder != base.post.initial.draft.folder || draft.awaitingSetup) return null
        if (!photos.fits(draft.photos, records[id]?.draft?.photos.orEmpty())) return null
        val record = if (id == null) {
            if (editId(base.destination, base.post.entry.path) != null ||
                reservedForCopy(base.destination, base.post.entry.path)) return null
            OutboxRecord(EDIT_VERSION, drawId() ?: return null, nextSeq(null), draft, null, null, editing)
        } else {
            val current = records[id] ?: return null
            if (current.queued != null || current.editing?.revision != revision || !current.editing.matches(base)) return null
            current.copy(draft = draft, editing = editing)
        }
        if (!writeRecord(record, NEW_RECORD_LIMIT)) return null
        records[record.id] = record
        publish()
        return record.id
    }

    @Synchronized
    internal fun editRevision(id: String): String? = records[id]?.editing?.revision

    @Synchronized
    internal fun loadEdit(id: String): PostEdit? {
        val record = records[id] ?: return null
        val editing = record.editing ?: return null
        if (!editing.matches(revisions.open(editing.revision) ?: return null)) return null
        return PostEdit(record.draft, editing.strip)
    }

    @Synchronized
    internal fun queueEdit(id: String, sentAt: OffsetDateTime, destination: Destination, delete: Boolean = false,
        used: Set<String> = emptySet(), unconnected: List<String> = emptyList(), children: List<ChildRepository> = emptyList()): QueueResult {
        val current = records[id]?.takeIf { it.queued == null } ?: return QueueResult.NotADraft
        val editing = current.editing ?: return QueueResult.NotADraft
        val base = revisions.open(editing.revision) ?: return QueueResult.WriteFailed
        return enqueueEdit(current, base, sentAt, destination, delete, used, unconnected, children)
    }

    /** A site row has no draft yet. Write the confirmed deletion in one step, without
     * replacing an unfinished edit or leaving a new one behind if the write fails. */
    @Synchronized
    internal fun queueDelete(revision: String, sentAt: OffsetDateTime, destination: Destination,
        unconnected: List<String> = emptyList(), children: List<ChildRepository> = emptyList()): QueueResult {
        if (!ensureListed()) return QueueResult.WriteFailed
        val base = revisions.open(revision) ?: return QueueResult.WriteFailed
        if (destination != base.destination) return QueueResult.WriteFailed
        if (editId(destination, base.post.entry.path) != null ||
            reservedForCopy(destination, base.post.entry.path)) return QueueResult.NotADraft
        val original = base.post.initial
        val editing = Editing(revision, destination, base.post.entry, original.strip)
        val current = OutboxRecord(EDIT_VERSION, drawId() ?: return QueueResult.WriteFailed, nextSeq(null),
            original.draft, null, null, editing)
        return enqueueEdit(current, base, sentAt, destination, delete = true, used = emptySet(), unconnected = unconnected, children = children)
    }

    private fun enqueueEdit(current: OutboxRecord, base: Revision, sentAt: OffsetDateTime, destination: Destination,
        delete: Boolean, used: Set<String>, unconnected: List<String>, children: List<ChildRepository>): QueueResult {
        val id = current.id
        val editing = current.editing ?: return QueueResult.NotADraft
        if (destination != editing.destination || !editing.matches(base)) return QueueResult.WriteFailed
        val draft = current.draft
        val folder = base.profile.folders.singleOrNull { it.path == draft.folder } ?: return QueueResult.WriteFailed
        if (draft.folder != base.post.initial.draft.folder || !delete && !photos.fits(draft.photos))
            return QueueResult.WriteFailed
        val (change, update) = try {
            base.change(PostEdit(draft, editing.strip), delete, used + photoReservations(id))
        } catch (_: IllegalArgumentException) {
            null
        } ?: return QueueResult.WriteFailed
        // A reservation in another draft is not proof of a file. Count only known paths
        // and actual photo writes already queued for this destination. Recheck on the live tip at send.
        if (change.required.isNotEmpty()) {
            val additions = records.values.asSequence().mapNotNull { it.queued }
                .filter { it.destination == destination }.flatMap { it.files.asSequence() }
                .filter { it.photo != null }.map { it.path }.toHashSet()
            if (change.required.any { it !in used && it !in additions }) return QueueResult.WriteFailed
        }
        val path = editing.original.path
        val layout = PostFile.Layout(folder.path, folder.fileName, folder.bundle)
        val named = if (delete) base.post.initial.draft else draft
        val title = named.title?.takeUnless { it.isBlank() } ?: path.substringAfterLast('/')
        val message = PostFile.message(if (delete) "delete" else "edit", title, layout, path)
        val prepared = PostFile.Prepared(layout, path, update?.bytes ?: byteArrayOf(), message, title,
            if (draft.draft && !delete) folder.draft else null, update?.photos.orEmpty())
        return enqueue(current, draft, prepared, sentAt, destination, path, change, unconnected = unconnected, children = children)
    }

    private fun enqueue(current: OutboxRecord, draft: PostDraft, prepared: PostFile.Prepared, sentAt: OffsetDateTime,
        destination: Destination, path: String, change: PostChange? = null,
        bundle: Map<TreeEntry, ByteArray> = emptyMap(), scheduled: Boolean = false,
        unconnected: List<String>, children: List<ChildRepository>): QueueResult {
        val id = current.id
        val content = linkedMapOf<String, ByteArray>()
        val entries = mutableListOf<FileRecord>()
        if (change?.delete != true) {
            val blob = Publishers.blobId(prepared.bytes)
            content[blob] = prepared.bytes
            entries += FileRecord(path, blob)
        }
        val referenced = if (change?.delete == true) emptyMap() else
            PostPhotos.referenced(draft).associateBy { it.sha256 to it.extension }
        for (photo in prepared.photos) {
            val source = referenced[photo.sha256 to photo.extension] ?: return QueueResult.WriteFailed
            val data = photos.read(source) ?: return QueueResult.WriteFailed
            val key = Publishers.blobId(data)
            val existing = content.putIfAbsent(key, data)
            if (existing != null && !existing.contentEquals(data)) return QueueResult.WriteFailed
            entries += FileRecord(photo.atPost(path), key, PhotoRecord(photo.sha256, photo.url))
        }
        if (entries.mapNotNull { it.photo?.sha256 }.toSet() != referenced.keys.map { it.first }.toSet()) {
            return QueueResult.WriteFailed
        }
        for ((entry, bytes) in bundle) {
            val relative = relocated(entry, change?.original ?: return QueueResult.WriteFailed)
                ?: return QueueResult.WriteFailed
            val target = PostFiles.join(path.substringBeforeLast('/', ""), relative)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            val old = content.putIfAbsent(entry.blobId, bytes)
            if (old != null && !old.contentEquals(bytes)) return QueueResult.WriteFailed
            entries += FileRecord(target, entry.blobId, PhotoRecord(digest, relative))
        }
        if (unconnected.blocksPath(path) || entries.any { unconnected.blocksPath(it.path) })
            return QueueResult.WriteFailed
        if (entries.drop(1).sumOf { content.getValue(it.blob).size.toLong() } > DraftPhotos.MAX_TOTAL)
            return QueueResult.WriteFailed
        val date = ISO_OFFSET_DATE_TIME.format(sentAt)
        val queued = QueuedRecord(prepared.title, prepared.layout, prepared.renderedPath, path, date,
            prepared.message, destination, prepared.draftRule, entries, attempt = null, failures = 0, change = change,
            dueAt = if (scheduled) date else null, targets = targetsFor(children, path, entries, change))
        val version = when {
            queued.targets.isNotEmpty() || entries.any { it.photo != null } -> guardedVersion(queued)
            scheduled -> SCHEDULED_VERSION
            else -> current.version
        }
        val record = current.copy(version = version,
            seq = nextSeq(except = id), draft = draft, queued = queued, attention = null)
        val bytes = encode(record, NEW_RECORD_LIMIT) ?: return QueueResult.WriteFailed
        if (change != null && queued.targets.isEmpty()) {
            // Reserve enough room for every possible removal plus a later refusal.
            val all = change.removals.mapTo(hashSetOf()) { it.path }
            val largest = claimOf(record, 0).attemptOn("0".repeat(40), all)
            val marked = record.copy(queued = queued.copy(attempt = largest))
            if (encode(marked, MAX_RECORD_BYTES - RECORD_HEADROOM_BYTES / 2) == null) return QueueResult.WriteFailed
        }
        val payloadDir = payloadDir(id)
        var madeDir = false
        val created = mutableListOf<Path>()
        var expired = false
        val stored = try {
            // Read without following links: the payload folder must be absent or a real folder, the blob name absent
            // or a regular file (replaced through the atomic write). Anything else fails before anything is written.
            when (attributesOf(payloadDir)?.isDirectory) {
                null -> {
                    Files.createDirectory(payloadDir)
                    madeDir = true
                }
                false -> return QueueResult.WriteFailed
                true -> Unit
            }
            val ready = content.all { (key, data) ->
                val target = payloadDir.resolve(key)
                when (attributesOf(target)?.isRegularFile) {
                    null -> created.add(target)
                    false -> return@all false
                    true -> Unit
                }
                files.write(target.toFile(), data)
            } && (entries.size == 1 && queued.targets.isEmpty() || files.sync(payloadDir.toFile()))
            // Copying photos may have used up the time left to confirm the schedule.
            expired = ready && scheduled && !canSchedule(sentAt)
            ready && !expired && files.write(recordFile(id), bytes)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!stored) {
            // No change was saved. Remove only what this attempt created. The next open prunes the rest.
            for (file in created) files.delete(file)
            if (madeDir) files.delete(payloadDir)
            return if (expired) QueueResult.InvalidTime else QueueResult.WriteFailed
        }
        val directDelete = change?.delete == true && id !in records
        records[id] = record
        deadlines[id] = Grace(clock() + UNDO_WINDOW.toNanos(), directDelete)
        publish()
        return QueueResult.Queued(path)
    }

    /** Restore the previous draft, or remove a deletion started without a draft. Null means nothing was undone. */
    @Synchronized
    fun undo(id: String): PostDraft? {
        val current = records[id] ?: return null
        val deadline = deadlines[id]
        if (!isWaiting(current) || current.queued?.attempt != null || deadline == null || deadline.until - clock() <= 0) return null
        if (deadline.directDelete) return current.draft.takeIf { discard(id) }
        return if (backToUnfinished(current)) current.draft else null
    }

    /**
     * Takes a queued item out of the queue for editing, in the same transition as [undo] ([backToUnfinished]), so its name
     * reservation, attention, mark and failure count go with the queue. An Unfinished item opens without a write.
     * Refused, changing nothing: an item a run holds, an Uncertain one and one with an attempt mark, because that push may
     * have reached the site. Uncertain is told apart before the mark: the sender keeps the mark of every item it makes
     * Uncertain, so a mark-first check would never answer [EditResult.Uncertain]. The store does not enforce that pairing,
     * which is why Uncertain is refused whether or not a mark is stored.
     */
    @Synchronized
    fun edit(id: String, expected: Attention.Stale? = null): EditResult {
        // A recovery action can remain visible after another decision has changed this item.
        if (expected != null && conflict(id, expected)?.queued?.change?.delete != false) return EditResult.Gone
        val current = records[id] ?: return EditResult.Gone
        val queued = current.queued ?: return EditResult.Opened(current.draft)
        when {
            id in claims -> return EditResult.Claimed
            current.attention is Attention.Uncertain -> return EditResult.Uncertain
            (current.attention as? Attention.Stale)?.missingFromPost == true -> return EditResult.Attempted
            queued.attempt != null -> return EditResult.Attempted
        }
        return if (backToUnfinished(current)) EditResult.Opened(current.draft) else EditResult.WriteFailed
    }

    /**
     * The one transition of a queued item back to Unfinished, for [undo] and [edit] after their own checks, under the lock:
     * the record rewritten under the same id and seq with the draft that was queued and neither queue nor attention, the
     * folder synced (a failed sync is ignored), the record installed, the Undo deadline dropped, the payload removed (what
     * stays is swept at the next open), then observers notified once. False: the record could not be written and nothing
     * changed.
     */
    private fun backToUnfinished(current: OutboxRecord): Boolean {
        val record = current.copy(version = if (current.editing == null) VERSION else EDIT_VERSION,
            queued = null, attention = null)
        if (!writeRecord(record)) return false
        files.sync(dir)
        records[record.id] = record
        deadlines.remove(record.id)
        // A payload left behind is removed at the next open.
        deleteTree(payloadDir(record.id))
        publish()
        return true
    }

    /**
     * Clears an attention other than Uncertain of this item only and resets its failure count; the mark stays. Only while
     * the stored attention still equals [expected], the cause the caller looked at: a cause that changed meanwhile stays.
     */
    @Synchronized
    fun retry(id: String, expected: Attention): Boolean = retryCurrent(id, expected)

    private fun matches(repair: FolderRepair, children: List<ChildRepository>): Boolean {
        val record = records[repair.id] ?: return false
        val queued = record.queued ?: return false
        return record.token === repair.revision && repair.destination == queued.destination &&
            repair.root == queued.folderProblem?.root && queued.targets.isNotEmpty() &&
            targetsFor(children, queued.path, queued.files, queued.change) == queued.targets
    }

    @Synchronized
    internal fun repaired(repair: FolderRepair, site: Site): Boolean {
        val failed = records[repair.id]?.queued?.folderProblem?.generation ?: return false
        val current = if (repair.root == null) site.generation
            else site.children.find { it.path == repair.root }?.generation ?: return false
        return current != failed && site.repository == repair.destination.address &&
            (site.branch ?: site.resolvedBranch) == repair.destination.branch && matches(repair, site.children)
    }

    @Synchronized
    internal fun retry(repair: FolderRepair, children: List<ChildRepository>): Boolean =
        matches(repair, children) && retryCurrent(repair.id, repair.reason)

    private fun retryCurrent(id: String, expected: Attention): Boolean {
        val current = records[id] ?: return false
        val queued = current.queued ?: return false
        val attention = current.attention
        if (attention is Attention.Stale && (attention.photo || attention.existing)) return false
        if (attention == null || attention is Attention.Uncertain || attention != expected || id in claims) return false
        return rewrite(current.copy(queued = queued.copy(failures = 0, folderProblem = null), attention = null))
    }

    @Synchronized
    internal fun approvePhoto(
        id: String, expected: Attention.PhotoUpload, destination: Destination, commit: () -> Boolean,
    ): Boolean {
        val record = records[id] ?: return false
        if (id in claims || record.attention != expected || record.queued?.destination != destination) return false
        return commit()
    }

    /** A decision applies only to the conflict the writer saw, never an ambiguous attempt. */
    private fun conflict(id: String, expected: Attention.Stale): OutboxRecord? =
        records[id]?.takeIf {
            expected.existing && it.attention == expected && id !in claims &&
                it.queued?.change != null && it.queued.attempt == null
        }

    @Synchronized
    internal fun dropMine(id: String, expected: Attention.Stale): Boolean =
        conflict(id, expected) != null && discard(id)

    /** Confirm replacing just this version of a regular post. Its media was never offered for removal. */
    @Synchronized
    internal fun overwrite(id: String, expected: Attention.Stale): Boolean {
        val record = conflict(id, expected) ?: return false
        val queued = record.queued ?: return false
        val change = queued.change ?: return false
        if (change.delete || change.asNew || expected.path != queued.path || !validRevision(record)) return false
        val target = TreeEntry(expected.path, expected.actualBlobId ?: return false, expected.actualMode ?: return false)
        val approved = change.copy(overwrite = target, removals = emptyList())
        return rewrite(record.copy(queued = queued.copy(change = approved, failures = 0), attention = null))
    }

    /** Download only original bundle bytes, without locking the queue. A concurrent decision wins. */
    internal fun keepAsNew(id: String, expected: Attention.Stale, sentAt: OffsetDateTime,
        destination: Destination, taken: Set<String>, shared: () -> Map<String, TreeEntry>,
        unconnected: List<String> = emptyList(), children: List<ChildRepository> = emptyList(), fetch: (TreeEntry) -> ByteArray?): QueueResult {
        val record = synchronized(this) { conflict(id, expected) } ?: return QueueResult.NotADraft
        val editing = record.editing ?: return QueueResult.NotADraft
        val change = record.queued?.change ?: return QueueResult.NotADraft
        if (change.delete || editing.destination != destination || change.required.isNotEmpty())
            return QueueResult.WriteFailed
        val base = revisions.open(editing.revision) ?: return QueueResult.WriteFailed
        if (!editing.matches(base)) return QueueResult.WriteFailed
        val sources = change.retained + change.copied
        if (!base.images.containsAll(sources)) return QueueResult.WriteFailed
        val copying = base.profile.media.naming == "beside-post" && base.profile.folders.singleOrNull {
            it.path == record.draft.folder
        }?.bundle == true
        val bundle = linkedMapOf<TreeEntry, ByteArray>()
        val edit = PostEdit(record.draft, editing.strip)
        val used = photoReservations(id)
        val prepared = try {
            val result = base.post.prepareCopy(base.profile, edit, sentAt, used + taken, sources.mapTo(hashSetOf()) { it.path })
            if (copying) {
                if (sources.size + result.photos.size > PostPhotos.LIMIT) return QueueResult.WriteFailed
                var remaining = DraftPhotos.MAX_TOTAL
                for (entry in sources) {
                    if (entry.mode != 0x81a4 || relocated(entry, editing.original) == null) return QueueResult.WriteFailed
                    val bytes = fetch(entry) ?: return QueueResult.WriteFailed
                    if (bytes.size !in 1..minOf(remaining, PhotoImport.MAX_PHOTO) ||
                        Publishers.blobId(bytes) != entry.blobId) return QueueResult.WriteFailed
                    remaining -= bytes.size
                    bundle[entry] = bytes
                }
            } else if (sources.isNotEmpty()) {
                // Check the latest known tree during resolution and again at publication.
                val current = shared()
                if (sources.any { it.mode != 0x81a4 || current[it.path] != it }) return QueueResult.WriteFailed
            }
            result
        } catch (_: GitError) {
            return QueueResult.WriteFailed
        } catch (_: IOException) {
            return QueueResult.WriteFailed
        } catch (_: IllegalArgumentException) {
            return QueueResult.WriteFailed
        }
        synchronized(this) {
            if (conflict(id, expected) !== record || used != photoReservations(id)) return QueueResult.NotADraft
            val path = PostFile.freePath(prepared.layout, prepared.renderedPath,
                taken + editing.original.path + reservedPaths(id)) ?: return QueueResult.NoFreeName
            if (base.profile.media.naming == "beside-post" && !copying && sources.isNotEmpty() &&
                path.substringBeforeLast('/', "") != editing.original.path.substringBeforeLast('/', ""))
                return QueueResult.WriteFailed
            val copy = PostChange(editing.original, delete = false, if (copying) emptyList() else sources,
                removals = emptyList(), required = emptyList(), asNew = true, copied = bundle.keys.toList())
            return enqueue(record, record.draft, prepared, sentAt, destination, path, copy, bundle, unconnected = unconnected, children = children)
        }
    }

    /** For Uncertain only: clears the attempt mark and the attention, so the item is sent as new. */
    @Synchronized
    fun sendAgain(id: String): Boolean {
        val current = records[id] ?: return false
        val queued = current.queued ?: return false
        if (current.attention !is Attention.Uncertain || id in claims || queued.attempt?.pair != null) return false
        return rewrite(current.copy(queued = queued.copy(attempt = null), attention = null))
    }

    /** A partial publication keeps its only receipt, including while it waits for repair. */
    @Synchronized
    fun discard(id: String): Boolean {
        if (id !in records || id in claims || records[id]?.queued?.attempt?.pair != null) return false
        if (!files.delete(recordFile(id).toPath())) return false
        files.sync(dir)
        records.remove(id)
        deadlines.remove(id)
        deleteTree(payloadDir(id))
        publish()
        return true
    }

    /** True when an item waits to be sent, and also while the outbox could not be listed yet, so a run finds out. */
    @Synchronized
    fun hasWaiting(): Boolean = !ensureListed() || records.values.any(::isWaiting)

    // Each queued record owns its time. Android has a limited number of scheduled jobs, so only the
    // earliest deadline occupies a timer slot. A timer has no payload and always rereads the queue.
    // A one-off run can have the post claimed when the timer fires. It still needs durable work.
    private fun schedules(): Sequence<Instant> = records.values.asSequence().filter { it.attention == null }
        .mapNotNull { it.queued?.dueAt?.let(::parseSentAt)?.toInstant() }

    /** Serialize the timer request with the record write, including a replacement after Edit or Undo. */
    @Synchronized
    internal fun armTimer(scheduler: OutboxScheduler, adding: OffsetDateTime? = null): Boolean {
        if (!ensureListed()) return false
        val first = listOfNotNull(schedules().minOrNull(), adding?.toInstant()).minOrNull()
        if (first == null) return scheduler.cancelTimer()
        return scheduler.wake(Duration.between(wallTime(), first).coerceAtLeast(Duration.ZERO))
    }

    /** Hand over every due post before advancing the timer. An early wake only arms its successor. */
    @Synchronized
    internal fun onWake(scheduler: OutboxScheduler): Boolean {
        if (!ensureListed()) return false
        val now = wallTime()
        if (schedules().any { it <= now } && !scheduler.onDue()) return false
        val next = schedules().filter { it > now }.minOrNull() ?: return true
        return scheduler.wake(Duration.between(now, next), early = true)
    }

    @Synchronized
    internal fun recoverDelivery(scheduler: () -> OutboxScheduler) {
        if (!hasWaiting()) return
        val now = wallTime()
        val next = schedules().filter { it > now }.minOrNull()
        // A foreground or network signal can repeat. Keep the existing chain and request at most one
        // fresh opportunity, confirming the durable work before replacing a timer that may be due.
        if ((hasReady() || schedules().any { it <= now }) && !scheduler().onAppOpened()) return
        if (next != null) scheduler().wake(Duration.between(now, next))
    }

    internal fun wallTime(): Instant = Instant.ofEpochMilli(wallClock())

    /** The clock may have gone back after a handoff. Preserve a new deadline crossed during this run,
     * but leave already eligible failures to the connected worker's normal retry policy. */
    @Synchronized
    internal fun restoreAfterRun(start: Instant, scheduler: () -> OutboxScheduler): Boolean {
        if (!ensureListed()) return false
        val now = wallTime()
        val next = schedules().filter { it > now }.minOrNull() ?: return true
        if (schedules().any { it > start && it <= now } && !scheduler().onDue()) return false
        return scheduler().wake(Duration.between(now, next))
    }

    /** Future posts wait for the next timer. They never keep the connected worker retrying. */
    @Synchronized
    internal fun hasReady(): Boolean = !ensureListed() || records.values.any(readyToClaim())

    /**
     * A pending push owns its old pins until it is reconciled, even while deferred or held.
     * When a reference reused every pin, the saved site tip is the only replay guard.
     * Rebuild the reservations once per queue scan, including after a restart.
     */
    private fun blockedByFolder(): (OutboxRecord) -> Boolean {
        val sites = hashMapOf<Destination, String>()
        val folders = hashMapOf<Destination, MutableMap<String, String>>()
        for (record in records.values) {
            val queued = record.queued ?: continue
            val pair = queued.attempt?.pair ?: continue
            if (pair.reservesSite) sites[queued.destination] = record.id
            val owners = folders.getOrPut(queued.destination) { hashMapOf() }
            for (target in queued.targets) owners[target.root] = record.id
        }
        return blocked@{ record ->
            val queued = record.queued ?: return@blocked false
            val site = sites[queued.destination]
            if (site != null && site != record.id) return@blocked true
            val owners = folders[queued.destination] ?: return@blocked false
            queued.targets.any { owners[it.root]?.let { id -> id != record.id } == true }
        }
    }

    private fun readyToClaim(): (OutboxRecord) -> Boolean {
        val blocked = blockedByFolder()
        return eligible@{ record ->
            val queued = record.queued ?: return@eligible false
            if (!isWaiting(record) || blocked(record)) return@eligible false
            val due = queued.dueAt
            queued.attempt?.pair != null || due == null || delayUntil(parseSentAt(due)) <= Duration.ZERO
        }
    }

    /** Null while another run is active. */
    @Synchronized
    internal fun beginRun(): Run? {
        if (activeRun != null) return null
        return Run().also { activeRun = it }
    }

    /** Releases the run's remaining claims. */
    @Synchronized
    internal fun endRun(run: Run) {
        checkActive(run)
        claims.values.removeIf { it.run === run }
        activeRun = null
        publish()
    }

    // A prepared push comes before fresh work. A post that became ready later can have a lower
    // sequence number than its parent, so reconstruct each chain from the recorded Git identities.
    private fun sendOrder(): List<OutboxRecord> {
        val (pairs, queue) = ordered().partition { it.queued?.attempt?.pair != null }
        val (prepared, fresh) = queue.partition { it.queued?.attempt?.prepared != null }
        if (prepared.isEmpty()) return pairs + queue
        fun OutboxRecord.receipt() = checkNotNull(queued?.attempt?.prepared)
        val byParent = prepared.groupBy { it.receipt().parent }
        val seen = hashSetOf<String>()
        return buildList(records.size) {
            for (record in prepared) {
                if (record.receipt().parent != record.queued?.attempt?.base) continue
                var current = record
                while (seen.add(current.id)) {
                    add(current)
                    current = byParent[current.receipt().commit]?.singleOrNull() ?: break
                }
            }
            // An incomplete chain still needs reconciliation, even when its first post is gone.
            prepared.filterTo(this) { it.id !in seen }
            addAll(pairs)
            addAll(fresh)
        }
    }

    /**
     * Claims due Waiting items outside their grace period in [sendOrder], at most [maxItems] and within [maxBytes] of
     * payload, but always at least one. An item without a mark whose payload file is missing gets attention Damaged
     * instead; a marked one is claimed without its bytes (size 0), so the run can reconcile it. Throws IOException,
     * having claimed nothing, when Damaged cannot be written or the outbox cannot be listed.
     */
    @Synchronized
    internal fun claim(run: Run, maxItems: Int, maxBytes: Long): List<Claim> {
        checkActive(run)
        require(maxItems >= 1) { "maxItems must be at least 1" }
        if (!ensureListed()) throw IOException("The outbox could not be listed")
        val now = clock()
        val taken = mutableListOf<Claim>()
        var total = 0L
        try {
            val ready = readyToClaim()
            for (record in sendOrder()) {
                if (taken.size >= maxItems) break
                if (!ready(record) || inGrace(record.id, now)) continue
                val size = if (!validRevision(record)) null else
                    payloadSize(record) ?: if (record.queued!!.attempt != null) 0L else null
                if (size == null) {
                    val damaged = record.copy(attention = Attention.Damaged)
                    if (!writeRecord(damaged)) throw IOException("A damaged item could not be marked")
                    files.sync(dir)
                    records[record.id] = damaged
                    continue
                }
                val paired = record.queued!!.targets.isNotEmpty()
                if (taken.isNotEmpty() && (paired || total + size > maxBytes)) break
                // A claim followed by release can return to exactly the same Waiting state.
                // Expire any open confirmation, including when no disk write was needed.
                if (paired) records[record.id] = record.copy()
                claims[record.id] = Held(run, size)
                taken += claimOf(record, size)
                if (paired) break
                total += size
            }
        } catch (e: IOException) {
            for (claim in taken) claims.remove(claim.id)
            publish()
            throw e
        }
        publish()
        return taken
    }

    /**
     * The payload files of a claim of [run], read without holding the store's lock. Null when a file is missing or
     * does not hold its blob; IOException on any other read failure.
     */
    internal fun payload(run: Run, claim: Claim): List<Payload>? {
        val (id, listed) = synchronized(this) {
            val record = held(run, claim.id).first
            record.id to record.queued!!.files
        }
        return listed.map { file ->
            val bytes = try {
                val size = (payloadAttributes(id, file.blob) ?: return null).size()
                if (file.photo != null && (claim.size == 0L || size !in 1..PhotoImport.MAX_PHOTO.toLong())) return null
                files.read(payloadDir(id).resolve(file.blob))
            } catch (_: NoSuchFileException) {
                return null
            }
            val blobId = Publishers.blobId(bytes)
            if (blobId != file.blob) return null
            if (file.photo != null && MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() != file.photo.sha256) {
                return null
            }
            Payload(file.path, bytes, blobId)
        }
    }

    /** Copy one held photo without claiming, editing or resending the post. Never use a caller's path on disk. */
    internal fun missingPhotoCopy(id: String, path: String): ByteArray? {
        val file = synchronized(this) {
            if (!ensureListed()) return null
            val record = records[id] ?: return null
            val issue = record.attention as? Attention.Stale ?: return null
            if (!issue.missingFromPost || issue.path != path) return null
            record.queued?.files?.singleOrNull { it.path == path && it.photo != null } ?: return null
        }
        return localPhoto(id, file.blob, file.photo!!.sha256)
    }

    /** Read only the original bytes. A file at the right path alone proves nothing. */
    internal fun localPhoto(id: String, blob: String, sha256: String? = null): ByteArray? {
        if (!idPattern.matches(id) || !blobPattern.matches(blob)) return null
        return try {
            if ((payloadAttributes(id, blob)?.size() ?: return null) !in 1..PhotoImport.MAX_PHOTO.toLong()) return null
            val bytes = files.read(payloadDir(id).resolve(blob))
            bytes.takeIf {
                Publishers.blobId(it) == blob && (sha256 == null ||
                    MessageDigest.getInstance("SHA-256").digest(it).toHexString() == sha256)
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** Staging may race a retry. Repair a damaged regular file only with its exact original bytes.
     * An interrupted save leaves at most an unlisted blob, swept during the next inventory. */
    @Synchronized
    internal fun retainImage(post: SavedPost, entry: TreeEntry, bytes: ByteArray): Boolean {
        val record = records[post.id] ?: return false
        if (record.token !== post.token || record.id in claims ||
            bytes.size !in 1..PhotoImport.MAX_PHOTO || Publishers.blobId(bytes) != entry.blobId) return false
        val directory = payloadDir(record.id)
        return try {
            if (Files.notExists(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory)
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return false
            val target = directory.resolve(entry.blobId)
            val regular = attributesOf(target)?.isRegularFile
            if (regular == false) return false
            val present = regular == true && localPhoto(record.id, entry.blobId) != null
            (present || files.write(target.toFile(), bytes)) && files.sync(directory.toFile())
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** The shortest remaining grace period of a due Waiting item; null when none runs. */
    @Synchronized
    internal fun nanosUntilClaimable(): Long? {
        val now = clock()
        return records.values.filter(readyToClaim()).mapNotNull { r -> deadlines[r.id]?.let { it.until - now }?.takeIf { it > 0 } }.minOrNull()
    }

    /** Unfinished work has no final bytes to scan. Keep the photos if any such use is possible. */
    @Synchronized
    internal fun coversPendingWrites(destination: Destination, batch: Set<String>): Boolean =
        unreadableCount.value == 0 && retained().none { record ->
            record.id !in batch && (record.queued?.destination ?: record.editing?.destination ?: destination) == destination
        }

    /** Every path the queued items other than [exceptId] will write. */
    @Synchronized
    internal fun reservedPaths(exceptId: String): Set<String> =
        buildSet {
            for (record in retained()) if (record.id != exceptId) {
                record.editing?.let { add(it.original.path) }
                for (file in record.queued?.files.orEmpty()) add(file.path)
            }
        }

    @Synchronized
    internal fun photoReservations(exceptId: String?): Set<String> = buildSet {
        for (record in retained()) {
            if (record.id == exceptId) continue
            addAll(PostPhotos.reservations(record.draft))
            for (file in record.queued?.files.orEmpty()) {
                add(file.path)
                file.photo?.url?.takeIf { it.startsWith('/') }?.let { add(it) }
            }
        }
    }

    /**
     * Writes [path] as the item's path; the payload does not move. Throws IllegalStateException while the item has an
     * attempt mark, and IllegalArgumentException for a path that is not a safe relative path of at most 2 048 units.
     * A name from `PostFile.freePath` never reaches that: it is the claim's rendered path, at most 1 024 units in every
     * readable record (rule 3), with a suffix of at most four units. Null: the record could not be written.
     */
    @Synchronized
    internal fun repath(run: Run, id: String, path: String): Claim? {
        val (current, held) = held(run, id)
        val queued = current.queued!!
        check(queued.change == null) { "An existing post keeps its original path" }
        check(queued.attempt == null) { "A marked item keeps its path until the mark is cleared" }
        require(isSafePath(path)) { "Not a relative repository path" }
        // An edit can open after the sender took its snapshot of the reserved paths.
        if (queued.targets.isNotEmpty() && path in reservedPaths(id)) return null
        val files = queued.files.mapIndexed { index, file ->
            when {
                index == 0 -> file.copy(path = path)
                file.photo?.beside == true -> file.copy(path = PostFiles.join(path.substringBeforeLast('/', ""), file.photo.url))
                else -> file
            }
        }
        return update(current.copy(queued = queued.copy(path = path, files = files)), held)
    }

    /**
     * Writes [attempt] and syncs the outbox folder, which also makes the item's earlier changes durable. The mark must
     * name the item's path and first blob and a 40 hex base (else IllegalArgumentException). Null: a storage failure,
     * and nothing may be published; when only the sync failed, the mark is on disk and in memory all the same.
     */
    @Synchronized
    internal fun markAttempt(run: Run, id: String, attempt: Attempt): Claim? {
        val (current, held) = held(run, id)
        val queued = current.queued!!
        require(attempt.fits(queued)) { "The mark must name the item's path, its blob and a commit" }
        if (attempt.pair != null) {
            val previous = queued.attempt
            require(previous == null || previous.base == attempt.base &&
                attempt.pair.follows(requireNotNull(previous.pair)))
            if (!validRevision(current)) return null
        } else if (queued.change != null) {
            // A legacy replay may add a receipt, but must keep every original expectation.
            val previous = queued.attempt
            require(previous == null || previous == attempt ||
                previous.prepared == null && attempt.prepared?.blobs == queued.files.map { it.blob } &&
                previous == attempt.copy(prepared = null, manifest = attempt.manifest?.removePrefix("v4:"))) {
                "A pending edit keeps its original outcome"
            }
            if (!validRevision(current)) return null
        }
        val version = if (attempt.prepared != null) guardedVersion(queued) else current.version
        val record = current.copy(version = version, queued = queued.copy(attempt = attempt))
        if (!writeRecord(record)) return null
        records[id] = record
        val durable = files.sync(dir)
        publish()
        return if (durable) claimOf(record, held.size) else null
    }

    @Synchronized
    internal fun clearAttempt(run: Run, id: String): Claim? {
        val (current, held) = held(run, id)
        if (current.queued?.attempt?.pair != null) return null
        return update(current.copy(queued = current.queued!!.copy(attempt = null)), held)
    }

    // A transport or access problem remains on the row until repaired. A conflict or a
    // decision about a possibly delivered post keeps the original evidence for the writer.
    private fun canRetire(reason: Attention?): Boolean = when (reason) {
        null, Attention.Failed, is Attention.PhotoUpload, Attention.KeyNotOnServer, Attention.SignInRefused,
        Attention.ReadOnly, is Attention.KeyChanged, Attention.ServerNotTrusted, is Attention.Redirected,
        is Attention.PushRefused, Attention.NoFilter, Attention.NotFound, Attention.KeyUnreadable,
        Attention.NoAuthor -> true
        is Attention.Uncertain, is Attention.Stale, Attention.Damaged, Attention.OtherDestination,
        Attention.DraftRuleChanged, Attention.NoFreeName -> false
    }

    /**
     * A confirmed guarded push prevents another push from the same base. Retire only receipts
     * verified absent on that tree, including a photo still waiting for the writer to restore access.
     * Check the tree outside the lock and compare the record again before changing it.
     */
    internal fun retireAttempts(run: Run, base: String, sent: List<Claim>, absent: (Claim) -> Boolean): Boolean {
        val destination = sent.first().destination
        val published = sent.mapTo(hashSetOf()) { it.id }
        val candidates = synchronized(this) {
            checkActive(run)
            records.values.filter { record ->
                val queued = record.queued
                queued?.destination == destination && record.id !in published &&
                    queued.attempt?.base == base && queued.attempt.prepared != null &&
                    canRetire(record.attention)
            }
        }
        for (record in candidates) {
            if (!absent(claimOf(record, 0))) continue
            synchronized(this) {
                checkActive(run)
                if (records[record.id] === record &&
                    !rewrite(record.copy(queued = record.queued!!.copy(attempt = null)))) return false
            }
        }
        return true
    }

    /**
     * Counts one more failure and answers the new count. Below [limit] only the count is written and the claim stays. At
     * [limit] the same record write also stores attention Failed, keeping the mark, and ends the claim; the folder is then
     * synced as for any attention. Null: nothing was written and the claim stays.
     */
    @Synchronized
    internal fun countFailure(run: Run, id: String, limit: Int, folder: FolderProblem? = null): Int? {
        require(limit >= 1) { "The limit must be at least 1" }
        val (current, _) = held(run, id)
        val queued = current.queued!!
        val count = queued.failures + 1
        if (count < limit) return if (rewrite(current.copy(queued = queued.copy(failures = count)))) count else null
        return if (stopForAttention(current.copy(queued = queued.copy(failures = count, folderProblem = folder),
                attention = Attention.Failed))) count else null
    }

    /**
     * Called after the post reached the site. Writes the item to the sent history (best effort: nothing that goes wrong
     * there changes the answer), then deletes the record, the commit point of sending, syncs, removes the claim and the
     * payload, and only then tells observers (the history, then the items). False: the record is still there and the
     * claim stays; a history entry already written stays too, because the post is on the site.
     */
    @Synchronized
    internal fun sent(run: Run, id: String): Boolean {
        val queued = held(run, id).first.queued!!
        val written = writeHistory { now ->
            if (queued.change?.delete == true) history.value.filterNot {
                it.path == queued.path && it.destination == queued.destination
            } else history.value + SentEntry(queued.path, queued.destination, now)
        }
        if (!files.delete(recordFile(id).toPath())) {
            if (written != null) history.value = written
            return false
        }
        files.sync(dir)
        records.remove(id)
        claims.remove(id)
        deadlines.remove(id)
        // A payload left behind is removed at the next open.
        deleteTree(payloadDir(id))
        if (written != null) history.value = written
        publish()
        return true
    }

    /**
     * Stores [reason] and ends the claim, in one record write: the reason, and the attempt mark removed only when
     * [clearMark] is true. The sender decides, never the reason alone: it clears only when it has proof that this
     * attempt pushed nothing. Uncertain with [clearMark] is an IllegalArgumentException, because Uncertain is a mark
     * that could not be reconciled. False: the record could not be written and the claim stays.
     */
    @Synchronized
    internal fun attention(run: Run, id: String, reason: Attention, clearMark: Boolean,
        folder: FolderProblem? = null): Boolean {
        val (current, _) = held(run, id)
        require(!clearMark || reason !is Attention.Uncertain) { "Uncertain keeps its mark until Send again" }
        val queued = current.queued!!
        val attempt = queued.attempt?.takeUnless { clearMark && it.pair == null }
        val problem = folder.takeIf { queued.targets.isNotEmpty() }
        return stopForAttention(current.copy(queued = queued.copy(attempt = attempt, folderProblem = problem), attention = reason))
    }

    /**
     * The one transition of a claimed item to an attention, for [attention] and for [countFailure] at its limit: the record
     * write, the folder sync, then the record installed, the claim ended and observers notified. False: nothing changed.
     */
    private fun stopForAttention(record: OutboxRecord): Boolean {
        if (!writeRecord(record)) return false
        files.sync(dir)
        records[record.id] = record
        claims.remove(record.id)
        publish()
        return true
    }

    /** Lets the claim go; does nothing for an item this run does not hold (any more). */
    @Synchronized
    internal fun release(run: Run, id: String) {
        checkActive(run)
        if (claims[id]?.run !== run) return
        claims.remove(id)
        publish()
    }

    private fun checkActive(run: Run) = check(run === activeRun) { "The token is not the active run" }

    /** Every run member: the token must be the active run and hold a claim on [id]. */
    private fun held(run: Run, id: String): Pair<OutboxRecord, Held> {
        checkActive(run)
        val held = claims[id]
        check(held != null && held.run === run) { "The item is not claimed by this run" }
        return records.getValue(id) to held
    }

    private fun update(record: OutboxRecord, held: Held): Claim? = if (rewrite(record)) claimOf(record, held.size) else null

    private fun rewrite(record: OutboxRecord): Boolean {
        if (!writeRecord(record)) return false
        records[record.id] = record
        publish()
        return true
    }

    private fun writeRecord(record: OutboxRecord, limit: Long = MAX_RECORD_BYTES): Boolean {
        val bytes = encode(record, limit) ?: return false
        return try {
            files.write(recordFile(record.id), bytes)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun recordFile(id: String) = File(dir, "$id$RECORD")

    private fun payloadDir(id: String): Path = File(dir, id).toPath()

    private fun ordered(): List<OutboxRecord> = records.values.sortedWith(compareBy({ it.seq }, { it.id }))

    private fun nextSeq(except: String?): Long = (records.values.filter { it.id != except }.maxOfOrNull { it.seq } ?: 0) + 1

    private fun isWaiting(record: OutboxRecord) = record.queued != null && record.attention == null && record.id !in claims

    private fun inGrace(id: String, now: Long) = deadlines[id]?.let { it.until - now > 0 } == true

    /** Shows the settled state; always the last step of a change. */
    private fun publish() {
        revision++
        val now = clock()
        deadlines.values.removeIf { it.until - now <= 0 }
        readable.value = buildMap {
            for (record in retained()) {
                val q = record.queued ?: continue
                if (q.attempt?.pair == null) continue
                put(record.id, SavedPost(record.id, q.title, q.destination, q.path, q.targets.map { it.root },
                    record.draft, record.editing, q.files, q.change, record.archive?.at, record.id in claims,
                    record.archive == null && isWaiting(record), record.token))
            }
        }
        val blocked = blockedByFolder()
        shown.value = ordered().map { record ->
            val queued = record.queued
            val state = when {
                queued == null -> OutboxState.Unfinished
                record.attention != null -> OutboxState.NeedsAttention(record.attention)
                record.id in claims -> OutboxState.Sending
                else -> OutboxState.Waiting(deadlines[record.id]?.until, behindFolder = blocked(record))
            }
            OutboxItem(record.id, record.seq, record.draft, queued?.let {
                Queued(it.title, it.path, parseSentAt(it.sentAt), it.message, it.destination, attempted = it.attempt != null,
                    deleting = it.change?.delete == true, copying = it.change?.asNew == true,
                    dueAt = it.dueAt?.let(::parseSentAt),
                    folders = if (it.targets.isEmpty()) null else FolderProgress(it.targets.map { target -> target.root },
                        it.attempt?.pair?.let { receipt -> receipt.folders.take(receipt.confirmed).any { step -> step.changed } }
                            ?: false, it.folderProblem, record.token))
            }, state, editing = record.editing != null)
        }
    }

    private fun claimOf(record: OutboxRecord, size: Long): Claim {
        val q = record.queued!!
        return Claim(record.id, q.layout, q.renderedPath, q.path, q.message, parseSentAt(q.sentAt), q.destination, q.draftRule,
            q.attempt, q.files, size, q.change, q.dueAt, q.targets)
    }

    /** A well-formed record still cannot authorize a change to an unrelated image. */
    private fun validRevision(record: OutboxRecord): Boolean {
        val editing = record.editing ?: return true
        val base = revisions.open(editing.revision) ?: return false
        val change = record.queued?.change ?: return false
        if (!editing.matches(base) || record.draft.folder != base.post.initial.draft.folder) return false
        val originals = base.images.toSet()
        return originals.containsAll(change.retained) && originals.containsAll(change.removals) &&
            originals.containsAll(change.copied)
    }

    /** The total length of the item's payload files; null when one is missing. */
    private fun payloadSize(record: OutboxRecord): Long? {
        var total = 0L
        var pictures = 0L
        for (file in record.queued!!.files) {
            val size = (payloadAttributes(record.id, file.blob) ?: return null).size()
            if (file.photo != null) {
                if (size !in 1..PhotoImport.MAX_PHOTO.toLong()) return null
                pictures += size
                if (pictures > DraftPhotos.MAX_TOTAL) return null
            }
            total += size
        }
        return total
    }

    /** Null when the payload file or its directory is missing or of another kind; IOException when it cannot be told. */
    private fun payloadAttributes(id: String, blob: String): BasicFileAttributes? {
        val directory = attributesOf(payloadDir(id)) ?: return null
        if (!directory.isDirectory) return null
        return attributesOf(payloadDir(id).resolve(blob))?.takeIf { it.isRegularFile }
    }

    private fun ensureListed(): Boolean {
        if (!listed) {
            listed = open()
            if (listed) publish()
        }
        return listed
    }

    /** A fresh id that no record, readable or not, payload directory or stage file uses. Null after too many collisions. */
    private fun drawId(): String? {
        repeat(MAX_DRAWS) {
            val id = newId()
            if (idPattern.matches(id) && id !in records && id !in archives && listOf("$id$RECORD", id, "$id$RECORD$STAGE").all(::isAbsent)) return id
        }
        return null
    }

    // Unlike !exists, notExists is false when existence cannot be determined.
    private fun isAbsent(name: String): Boolean = try {
        Files.notExists(dir.toPath().resolve(name), NOFOLLOW_LINKS)
    } catch (_: SecurityException) {
        false
    }

    /**
     * Reads every entry of [dir] named like a record, of any type, then removes stage files, payload folders (named
     * like an id) with no record entry, and payload files a readable record does not list. Listings: the root listing
     * gates the store (false, having deleted nothing, when it fails); the inventory of every readable record's payload
     * folder gates the cleanup (one failed listing skips all of it until a later open); listings inside trees already
     * known to be garbage happen while they are deleted.
     */
    private fun open(coldStart: Boolean = false): Boolean {
        val root = dir.toPath()
        val entries = try {
            Files.createDirectories(root)
            files.list(root)
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
        val names = entries.mapTo(HashSet()) { it.fileName.toString() }
        val found = HashMap<String, OutboxRecord>()
        var unreadableEntries = 0
        for (entry in entries) {
            val name = entry.fileName.toString()
            if (!name.endsWith(RECORD) || name == HISTORY) continue
            val record = readRecord(entry, name.removeSuffix(RECORD))
            if (record == null) unreadableEntries++ else found[record.id] = record
        }
        val contents = HashMap<String, List<Path>>()
        var complete = true
        for (entry in entries) {
            val name = entry.fileName.toString()
            if (name !in found || !Files.isDirectory(entry, NOFOLLOW_LINKS)) continue
            try {
                contents[name] = files.list(entry)
            } catch (_: IOException) {
                complete = false
            } catch (_: SecurityException) {
                complete = false
            }
        }
        if (complete) {
            for (entry in entries) {
                val name = entry.fileName.toString()
                val directory = Files.isDirectory(entry, NOFOLLOW_LINKS)
                val record = found[name]
                when {
                    directory && record != null -> prune(entry, record, contents.getValue(name))
                    directory && idPattern.matches(name) && "$name$RECORD" !in names -> deleteTree(entry)
                    !directory && name.endsWith(STAGE) -> files.delete(entry)
                }
            }
        }
        if (coldStart && complete && unreadableEntries == 0) {
            photos.prune(found.values.flatMapTo(HashSet()) { it.draft.photos.map { photo -> photo.sha256 } })
            revisions.prune(found.values.mapNotNullTo(HashSet()) { it.editing?.revision })
        }
        records.clear()
        archives.clear()
        for ((id, record) in found) {
            if (record.archive == null) records[id] = record else archives[id] = record
        }
        unreadableCount.value = unreadableEntries
        history.value = if (HISTORY in names) readHistory() else emptyList()
        return true
    }

    /**
     * The entries of `sent.json` that are kept (see [kept]) on one reading of the wall clock; empty for anything but a
     * regular file of at most 1 MiB that holds a list of entries which encodes back strictly ([encodeHistory]), so the
     * flow never holds what the file could not. Nothing here fails the store.
     */
    private fun readHistory(): List<SentEntry> = try {
        val path = File(dir, HISTORY).toPath()
        val attributes = attributesOf(path)
        val entries = if (attributes == null || !attributes.isRegularFile || attributes.size() > MAX_RECORD_BYTES) null
        else files.read(path).takeIf { it.size <= MAX_RECORD_BYTES }
            ?.let { json.decodeFromString<List<SentEntry>>(it.decodeToString(throwOnInvalidSequence = true)) }
        if (entries == null || encodeHistory(entries) == null) emptyList() else kept(entries, wallClock())
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Writes the kept part of the list [build] makes from one reading of the wall clock to `sent.json` through the file
     * seam, without its oldest entries when the whole would be over 1 MiB. Answers exactly what was written; null when
     * nothing was (also when the list does not encode strictly). Nothing here, the clock included, fails the caller.
     */
    private fun writeHistory(build: (now: Long) -> List<SentEntry>): List<SentEntry>? = try {
        val now = wallClock()
        val all = kept(build(now), now)
        // The list is "[", the entries joined by ",", then "]": size each entry once and keep the newest that fit.
        val sizes = all.map { (encodeHistory(listOf(it)) ?: return null).size - 2L }
        var start = all.size
        var total = 2L
        while (start > 0) {
            val next = total + sizes[start - 1] + if (start < all.size) 1 else 0   // and a comma after it, unless last
            if (next > MAX_RECORD_BYTES) break
            total = next
            start--
        }
        val keep = all.subList(start, all.size).toList()
        val bytes = encodeHistory(keep)?.takeIf { it.size <= MAX_RECORD_BYTES }
        if (bytes != null && files.write(File(dir, HISTORY), bytes)) keep else null
    } catch (_: Exception) {
        null
    }

    /**
     * The entries fresh at [now] on the wall clock ([SentEntry.freshAt]: younger than 24 hours and not after [now]),
     * oldest first, and of several entries for the same path and destination only the newest (the later one of equal times).
     */
    private fun kept(entries: List<SentEntry>, now: Long): List<SentEntry> {
        val seen = HashSet<Pair<String, Destination>>()
        return entries.filter { it.freshAt(now) }.sortedBy { it.at }
            .asReversed().filter { seen.add(it.path to it.destination) }.asReversed()
    }

    private fun prune(payloadDir: Path, record: OutboxRecord, children: List<Path>) {
        val listed = record.queued?.files.orEmpty().mapTo(HashSet()) { it.blob }
        listed.addAll(record.archive?.blobs.orEmpty())
        for (child in children) {
            if (child.fileName.toString() !in listed) deleteTree(child)
        }
        if (listed.isEmpty()) files.delete(payloadDir)
    }

    /** Deletes [path] and everything under it, without following links. False when something stays. */
    private fun deleteTree(path: Path): Boolean {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            val children = try {
                files.list(path)
            } catch (_: IOException) {
                return false
            } catch (_: SecurityException) {
                return false
            }
            var all = true
            for (child in children) if (!deleteTree(child)) all = false
            if (!all) return false
        }
        return files.delete(path)
    }

    /** Null for anything but a regular file of at most 1 MiB holding a record that meets rule 3. */
    private fun readRecord(path: Path, fileId: String): OutboxRecord? = try {
        val attributes = attributesOf(path)
        if (attributes == null || !attributes.isRegularFile || attributes.size() > MAX_ARCHIVE_BYTES) null
        else files.read(path).takeIf { it.size <= MAX_ARCHIVE_BYTES }
            ?.let { bytes ->
                json.decodeFromString<OutboxRecord>(bytes.decodeToString(throwOnInvalidSequence = true))
                    .takeIf { bytes.size <= MAX_RECORD_BYTES || it.version == ARCHIVE_VERSION }
            }
            ?.takeIf { it.id == fileId && it.isReadable() }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

@Serializable
private data class OutboxRecord(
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
private data class QueuedRecord(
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

private const val VERSION = 1
private const val EDIT_VERSION = 2
// Earlier readers ignore unknown fields. Only a new version stops them sending a scheduled post immediately.
private const val SCHEDULED_VERSION = 3
// A reader that ignores new fields must never substitute raw media or lose a chosen time.
private const val GUARDED_VERSION = 4
private const val GUARDED_SCHEDULED_VERSION = 5
private const val PAIR_VERSION = 6
private const val PAIR_SCHEDULED_VERSION = 7
private const val ARCHIVE_VERSION = 8
private fun guardedVersion(queue: QueuedRecord) = when {
    queue.targets.isNotEmpty() -> if (queue.dueAt == null) PAIR_VERSION else PAIR_SCHEDULED_VERSION
    queue.dueAt == null -> GUARDED_VERSION
    else -> GUARDED_SCHEDULED_VERSION
}
private const val RECORD = ".json"
private const val STAGE = ".tmp"
/** The sent history: not a record, though it ends in [RECORD]. */
private const val HISTORY = "sent.json"
private const val HISTORY_AGE_MILLIS = 24L * 60 * 60 * 1000
private const val MAX_DRAWS = 32
private const val MAX_RECORD_BYTES = 1L shl 20
// An archive can also list locally retained photos even when the last live update filled the record.
private const val MAX_ARCHIVE_BYTES = 2 * MAX_RECORD_BYTES
/** Room a record keeps when it is created or queued, so that every later transition still fits. */
// Enough: a path copy is at most 6 KiB, so the mark, an attention with a path or a 12 KiB refusal, and a rename fit together.
private const val RECORD_HEADROOM_BYTES = 64L * 1024
private const val NEW_RECORD_LIMIT = MAX_RECORD_BYTES - RECORD_HEADROOM_BYTES
/** The longest path, file path or mark path a record may hold, in UTF-16 units. */
private const val MAX_PATH_UNITS = 2048
/** The longest rendered path or folder a record may hold: a name allocated from it stays far below [MAX_PATH_UNITS]. */
private const val MAX_RENDERED_UNITS = MAX_PATH_UNITS / 2
private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
private val idPattern = Regex("[0-9a-f]{16}")
private val blobPattern = Regex("[0-9a-f]{40}")
private val idRandom = SecureRandom()

private fun randomId(): String = ByteArray(8).also(idRandom::nextBytes).toHexString()

/** The bytes of a history, encoded strictly like a record; null when it is not valid text (a lone surrogate). */
private fun encodeHistory(entries: List<SentEntry>): ByteArray? = try {
    json.encodeToString(entries).encodeToByteArray(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}

private fun parseSentAt(text: String): OffsetDateTime = OffsetDateTime.parse(text, ISO_OFFSET_DATE_TIME)

/**
 * The bytes of [record], or null when it would not read back (it breaks rule 3 or is not valid text) or is longer than
 * [limit]: 1 MiB, or [NEW_RECORD_LIMIT] when it is created or queued.
 */
private fun encode(record: OutboxRecord, limit: Long): ByteArray? {
    if (!record.isReadable()) return null
    val bytes = try {
        json.encodeToString(record).encodeToByteArray(throwOnInvalidSequence = true)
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
private fun OutboxRecord.isReadable(): Boolean {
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
    if (draft.photos.size > PostPhotos.LIMIT || draft.photos.any { !DraftPhotos.valid(it) }) return false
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
    if (q.files.any { !blobPattern.matches(it.blob) }) return false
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
private fun manifest(files: List<FileRecord>, change: PostChange?, removals: List<Int>, dueAt: String?): String? {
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

private fun Attempt.fits(queued: QueuedRecord): Boolean {
    val change = queued.change
    if ((pair != null) != queued.targets.isNotEmpty()) return false
    if (pair != null && (prepared != null || removals.isNotEmpty() ||
            !pair.matches(this, queued.destination, queued.sentAt, queued.message, queued.targets, queued.files))) return false
    if (removals.isNotEmpty()) {
        if (change == null || removals.any { it !in change.removals.indices } ||
            removals.zipWithNext().any { (a, b) -> a >= b }) return false
    }
    return blobPattern.matches(base) && path == queued.path &&
        blob == (queued.files.firstOrNull()?.blob ?: change?.original?.blobId) &&
        manifest == manifest(queued.files, change, removals, queued.dueAt).let { if (prepared == null) it else "v4:" + it.orEmpty() } &&
        (prepared == null || prepared.matches(this, queued.destination, queued.sentAt, queued.message, queued.files, change))
}

/** At most [MAX_PATH_UNITS] units, relative, without empty, "." or ".." segments, backslashes or control characters. */
internal fun isSafePath(path: String): Boolean = path.length <= MAX_PATH_UNITS &&
    path.none { it == '\\' || it.isISOControl() } && path.split('/').none { it.isEmpty() || it == "." || it == ".." }

private fun attributesOf(path: Path): BasicFileAttributes? = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}

/** The store's file operations; tests replace them to fail at exact points. */
internal interface OutboxFiles {
    /** The entries of [dir]; IOException when it cannot be listed. */
    fun list(dir: Path): List<Path>
    fun read(file: Path): ByteArray
    /** [atomicWrite]: stage, sync, then the final rename. False leaves [file] as it was. */
    fun write(file: File, bytes: ByteArray): Boolean
    /** Deletes one file or empty directory; true when it is gone. */
    fun delete(path: Path): Boolean
    /** Makes the entries of [dir] (renames and deletions) durable; false when that failed. */
    fun sync(dir: File): Boolean
}

internal object DiskFiles : OutboxFiles {
    override fun list(dir: Path): List<Path> = try {
        Files.newDirectoryStream(dir).use { it.toList() }
    } catch (e: DirectoryIteratorException) {
        throw e.cause ?: IOException(e)
    }

    override fun read(file: Path): ByteArray = Files.readAllBytes(file)

    override fun write(file: File, bytes: ByteArray): Boolean = atomicWrite(file, bytes)

    override fun delete(path: Path): Boolean = try {
        Files.deleteIfExists(path)
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    override fun sync(dir: File): Boolean = try {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
