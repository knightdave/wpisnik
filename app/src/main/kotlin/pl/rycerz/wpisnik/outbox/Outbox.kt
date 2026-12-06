package pl.rycerz.wpisnik.outbox

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.data.atomicWrite
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.time.DateTimeException
import java.time.Duration
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME

/** Where a queued post goes: the remote address and the effective branch at Send. */
@Serializable
data class Destination(val address: String, val branch: String)

sealed interface QueueResult {
    data class Queued(val path: String) : QueueResult
    data object NotADraft : QueueResult
    data object NoFreeName : QueueResult
    data object WriteFailed : QueueResult
}

data class OutboxItem(val id: String, val seq: Long, val draft: PostDraft, val queued: Queued?, val state: OutboxState)

data class Queued(val title: String, val path: String, val sentAt: OffsetDateTime, val message: String,
    val destination: Destination)

sealed interface OutboxState {
    data object Unfinished : OutboxState
    data class Waiting(val undoUntil: Long?) : OutboxState           // on Outbox.elapsed(); null: Undo is not offered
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
    @Serializable @SerialName("stale") data class Stale(val path: String, val actualBlobId: String?) : Attention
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
}

/** A run's token: only the active run may claim, change or release items. */
internal class Run

/** Written before a push: the tip it was built on, and the path and blob it adds. */
@Serializable
internal data class Attempt(val base: String, val path: String, val blob: String)

internal class Payload(val path: String, val bytes: ByteArray, val blobId: String)

/** A queued item held by one run. [size] is the payload length measured when it was claimed. */
internal class Claim(val id: String, val layout: PostFile.Layout, val renderedPath: String, val path: String,
    val message: String, val sentAt: OffsetDateTime, val destination: Destination, val draftRule: DraftRule?,
    val attempt: Attempt?, val blob: String, val size: Long)

/**
 * Drafts and queued posts on disk: one record `<id>.json` per item and its payload files `<id>/<blobId>` in [dir].
 * Payloads are written before their record and removed after it, both through [atomicWrite]. A failed write leaves the
 * disk and [items] as they were. Records that cannot be read are kept with their payload directory and never touched.
 * One instance per process (it keeps the Undo grace periods and the claims); call it off the main thread.
 */
class Outbox internal constructor(private val dir: File, private val clock: () -> Long, private val newId: () -> String) {
    /** [elapsed] is a monotonic clock in nanoseconds; the Undo grace period runs on it, never on wall-clock time. */
    constructor(dir: File, elapsed: () -> Long) : this(dir, elapsed, ::randomId)

    companion object {
        val UNDO_WINDOW: Duration = Duration.ofSeconds(5)
    }

    private class Held(val run: Run, val size: Long)

    private val shown = MutableStateFlow<List<OutboxItem>>(emptyList())
    /** Every readable item, ascending seq. A Waiting item's undoUntil is compared with [elapsed]. */
    val items: StateFlow<List<OutboxItem>> = shown.asStateFlow()
    private val unreadableCount = MutableStateFlow(0)
    val unreadable: StateFlow<Int> = unreadableCount.asStateFlow()

    private val records = HashMap<String, OutboxRecord>()
    private val deadlines = HashMap<String, Long>()          // grace periods, in memory only
    private val claims = HashMap<String, Held>()
    private var activeRun: Run? = null
    private var listed = false

    init {
        synchronized(this) {
            listed = open()
            publish()
        }
    }

    fun elapsed(): Long = clock()

    /** A null [id] creates an Unfinished item; otherwise only an existing Unfinished item is rewritten. Null: not saved. */
    @Synchronized
    fun saveDraft(id: String?, draft: PostDraft): String? {
        if (id == null) {
            if (!ensureListed()) return null
            val created = drawId() ?: return null
            val record = OutboxRecord(VERSION, created, nextSeq(except = null), draft, queued = null, attention = null)
            return if (rewrite(record)) created else null
        }
        val current = records[id]?.takeIf { it.queued == null } ?: return null
        return if (rewrite(current.copy(draft = draft))) id else null
    }

    /**
     * Moves the Unfinished item [id] to queued exactly once, at the first name free of [taken] and of the other items.
     * The grace period starts only after the record was written.
     */
    @Synchronized
    fun queue(id: String, draft: PostDraft, prepared: PostFile.Prepared, sentAt: OffsetDateTime,
        destination: Destination, taken: Collection<String>): QueueResult {
        if (!ensureListed()) return QueueResult.WriteFailed
        val current = records[id]?.takeIf { it.queued == null && id !in claims } ?: return QueueResult.NotADraft
        val path = PostFile.freePath(prepared.layout, prepared.renderedPath, taken + reservedPaths(id))
            ?: return QueueResult.NoFreeName
        val blob = Publishers.blobId(prepared.bytes)
        val queued = QueuedRecord(prepared.title, prepared.layout, prepared.renderedPath, path, ISO_OFFSET_DATE_TIME.format(sentAt),
            prepared.message, destination, prepared.draftRule, listOf(FileRecord(path, blob)), attempt = null, failures = 0)
        val record = current.copy(seq = nextSeq(except = id), draft = draft, queued = queued, attention = null)
        // Never write a record that would not read back.
        if (!record.isReadable()) return QueueResult.WriteFailed
        val payloadDir = File(dir, id)
        val payloadWritten = try {
            Files.createDirectories(payloadDir.toPath())
            atomicWrite(File(payloadDir, blob), prepared.bytes)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!payloadWritten || !writeRecord(record)) {
            // The record still says Unfinished, so nothing refers to the payload; the next open removes what stays.
            deleteTree(payloadDir.toPath())
            return QueueResult.WriteFailed
        }
        records[id] = record
        deadlines[id] = clock() + UNDO_WINDOW.toNanos()
        publish()
        return QueueResult.Queued(path)
    }

    /** Within the grace period of a Waiting item: back to Unfinished with the same id. Null: not undone. */
    @Synchronized
    fun undo(id: String): PostDraft? {
        val current = records[id] ?: return null
        val deadline = deadlines[id]
        if (!isWaiting(current) || deadline == null || deadline - clock() <= 0) return null
        if (!rewrite(current.copy(queued = null))) return null
        deadlines.remove(id)
        // A payload left behind is removed at the next open.
        deleteTree(File(dir, id).toPath())
        return current.draft
    }

    /** Clears an attention other than Uncertain of this item only and resets its failure count. */
    @Synchronized
    fun retry(id: String): Boolean {
        val current = records[id] ?: return false
        val queued = current.queued ?: return false
        val attention = current.attention
        if (attention == null || attention is Attention.Uncertain || id in claims) return false
        return rewrite(current.copy(queued = queued.copy(failures = 0), attention = null))
    }

    /** For Uncertain only: clears the attempt mark and the attention, so the item is sent as new. */
    @Synchronized
    fun sendAgain(id: String): Boolean {
        val current = records[id] ?: return false
        val queued = current.queued ?: return false
        if (current.attention !is Attention.Uncertain || id in claims) return false
        return rewrite(current.copy(queued = queued.copy(attempt = null), attention = null))
    }

    /** Deletes an unclaimed item in any state: the record first, then its payload. */
    @Synchronized
    fun discard(id: String): Boolean {
        if (id !in records || id in claims) return false
        if (!deletePath(recordFile(id).toPath())) return false
        records.remove(id)
        deadlines.remove(id)
        publish()
        deleteTree(File(dir, id).toPath())
        return true
    }

    /** True when an item waits to be sent, and also while the outbox could not be listed yet, so a run finds out. */
    @Synchronized
    fun hasWaiting(): Boolean = !ensureListed() || records.values.any(::isWaiting)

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

    /**
     * Claims Waiting items outside their grace period in ascending seq, at most [maxItems] and within [maxBytes] of
     * payload, but always at least one. An item whose payload file is missing gets attention Damaged instead.
     * Throws IOException when that cannot be written or the outbox cannot be listed.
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
            for (record in ordered()) {
                if (taken.size >= maxItems) break
                if (!isWaiting(record) || inGrace(record.id, now)) continue
                val size = payloadSize(record)
                if (size == null) {
                    val damaged = record.copy(attention = Attention.Damaged)
                    if (!writeRecord(damaged)) throw IOException("A damaged item could not be marked")
                    records[record.id] = damaged
                    continue
                }
                if (taken.isNotEmpty() && total + size > maxBytes) break
                claims[record.id] = Held(run, size)
                taken += claimOf(record, size)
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
        val (id, files) = synchronized(this) {
            val record = held(run, claim.id).first
            record.id to record.queued!!.files
        }
        return files.map { file ->
            val bytes = try {
                payloadAttributes(id, file.blob) ?: return null
                Files.readAllBytes(payloadPath(id, file.blob))
            } catch (_: NoSuchFileException) {
                return null
            }
            val blobId = Publishers.blobId(bytes)
            if (blobId != file.blob) return null
            Payload(file.path, bytes, blobId)
        }
    }

    /** The shortest remaining grace period of a Waiting item; null when none runs. */
    @Synchronized
    internal fun nanosUntilClaimable(): Long? {
        val now = clock()
        return records.values.filter(::isWaiting).mapNotNull { r -> deadlines[r.id]?.let { it - now }?.takeIf { it > 0 } }.minOrNull()
    }

    /** Every path the queued items other than [exceptId] will write. */
    @Synchronized
    internal fun reservedPaths(exceptId: String): Set<String> =
        records.values.filter { it.id != exceptId }.flatMapTo(HashSet()) { r -> r.queued?.files.orEmpty().map { it.path } }

    /** Writes [path] as the item's path; the payload does not move. Null: the record could not be written. */
    @Synchronized
    internal fun repath(run: Run, id: String, path: String): Claim? {
        val (current, held) = held(run, id)
        require(isSafePath(path)) { "Not a relative repository path" }
        val queued = current.queued!!
        val files = listOf(queued.files[0].copy(path = path)) + queued.files.drop(1)
        return update(current.copy(queued = queued.copy(path = path, files = files)), held)
    }

    @Synchronized
    internal fun markAttempt(run: Run, id: String, attempt: Attempt): Claim? {
        val (current, held) = held(run, id)
        require(isSafePath(attempt.path) && blobPattern.matches(attempt.blob)) { "Not a valid attempt mark" }
        return update(current.copy(queued = current.queued!!.copy(attempt = attempt)), held)
    }

    @Synchronized
    internal fun clearAttempt(run: Run, id: String): Claim? {
        val (current, held) = held(run, id)
        return update(current.copy(queued = current.queued!!.copy(attempt = null)), held)
    }

    /** The new failure count; null: the record could not be written. The claim stays. */
    @Synchronized
    internal fun countFailure(run: Run, id: String): Int? {
        val (current, _) = held(run, id)
        val queued = current.queued!!
        val count = queued.failures + 1
        return if (rewrite(current.copy(queued = queued.copy(failures = count)))) count else null
    }

    /** Deletes the record, the commit point of sending, then the payload. False: the record is still there. */
    @Synchronized
    internal fun sent(run: Run, id: String): Boolean {
        held(run, id)
        if (!deletePath(recordFile(id).toPath())) return false
        records.remove(id)
        claims.remove(id)
        deadlines.remove(id)
        publish()
        // A payload left behind is removed at the next open.
        deleteTree(File(dir, id).toPath())
        return true
    }

    /** Stores [reason] and ends the claim. False: the record could not be written and the claim stays. */
    @Synchronized
    internal fun attention(run: Run, id: String, reason: Attention): Boolean {
        val (current, _) = held(run, id)
        val record = current.copy(attention = reason)
        if (!writeRecord(record)) return false
        records[id] = record
        claims.remove(id)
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

    private fun writeRecord(record: OutboxRecord): Boolean {
        if (!record.isReadable()) return false
        return try {
            atomicWrite(recordFile(record.id), json.encodeToString(record).encodeToByteArray(throwOnInvalidSequence = true))
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun recordFile(id: String) = File(dir, "$id$RECORD")

    private fun ordered(): List<OutboxRecord> = records.values.sortedWith(compareBy({ it.seq }, { it.id }))

    private fun nextSeq(except: String?): Long = (records.values.filter { it.id != except }.maxOfOrNull { it.seq } ?: 0) + 1

    private fun isWaiting(record: OutboxRecord) = record.queued != null && record.attention == null && record.id !in claims

    private fun inGrace(id: String, now: Long) = deadlines[id]?.let { it - now > 0 } == true

    private fun publish() {
        val now = clock()
        deadlines.values.removeIf { it - now <= 0 }
        shown.value = ordered().map { record ->
            val queued = record.queued
            val state = when {
                queued == null -> OutboxState.Unfinished
                record.attention != null -> OutboxState.NeedsAttention(record.attention)
                record.id in claims -> OutboxState.Sending
                else -> OutboxState.Waiting(deadlines[record.id])
            }
            OutboxItem(record.id, record.seq, record.draft,
                queued?.let { Queued(it.title, it.path, parseSentAt(it.sentAt), it.message, it.destination) }, state)
        }
    }

    private fun claimOf(record: OutboxRecord, size: Long): Claim {
        val q = record.queued!!
        return Claim(record.id, q.layout, q.renderedPath, q.path, q.message, parseSentAt(q.sentAt), q.destination, q.draftRule,
            q.attempt, q.files[0].blob, size)
    }

    /** The total length of the item's payload files; null when one is missing. */
    private fun payloadSize(record: OutboxRecord): Long? {
        var total = 0L
        for (file in record.queued!!.files) total += (payloadAttributes(record.id, file.blob) ?: return null).size()
        return total
    }

    private fun payloadPath(id: String, blob: String): Path = File(File(dir, id), blob).toPath()

    /** Null when the payload file or its directory is missing or of another kind; IOException when it cannot be told. */
    private fun payloadAttributes(id: String, blob: String): BasicFileAttributes? {
        val directory = attributesOf(File(dir, id).toPath()) ?: return null
        if (!directory.isDirectory) return null
        return attributesOf(payloadPath(id, blob))?.takeIf { it.isRegularFile }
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
            if (idPattern.matches(id) && id !in records && listOf("$id$RECORD", id, "$id$RECORD.tmp").all(::isAbsent)) return id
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
     * Lists [dir] and reads every record, then removes stage files, payload directories without a record file and
     * payload files a readable record does not list. False, having deleted nothing, when the listing fails.
     */
    private fun open(): Boolean {
        val root = dir.toPath()
        val entries = try {
            Files.createDirectories(root)
            Files.newDirectoryStream(root).use { it.toList() }
        } catch (_: IOException) {
            return false
        } catch (_: DirectoryIteratorException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
        val names = entries.mapTo(HashSet()) { it.fileName.toString() }
        val found = HashMap<String, OutboxRecord>()
        var unreadableRecords = 0
        for (entry in entries) {
            val name = entry.fileName.toString()
            if (!name.endsWith(RECORD) || Files.isDirectory(entry, NOFOLLOW_LINKS)) continue
            val id = name.removeSuffix(RECORD)
            val record = readRecord(entry, id)
            if (record == null) unreadableRecords++ else found[id] = record
        }
        // Everything is known; only now remove leftovers. A failed removal is tried again at the next open.
        for (entry in entries) {
            val name = entry.fileName.toString()
            if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                val record = found[name]
                when {
                    "$name$RECORD" !in names -> deleteTree(entry)
                    record != null -> prune(entry, record)
                }
            } else if (name.endsWith(".tmp")) {
                deletePath(entry)
            }
        }
        records.clear()
        records.putAll(found)
        unreadableCount.value = unreadableRecords
        return true
    }

    private fun prune(payloadDir: Path, record: OutboxRecord) {
        val listed = record.queued?.files.orEmpty().mapTo(HashSet()) { it.blob }
        val children = try {
            Files.newDirectoryStream(payloadDir).use { it.toList() }
        } catch (_: IOException) {
            return
        } catch (_: DirectoryIteratorException) {
            return
        } catch (_: SecurityException) {
            return
        }
        for (child in children) {
            if (child.fileName.toString() !in listed) deleteTree(child)
        }
        if (listed.isEmpty()) deletePath(payloadDir)
    }

    private fun readRecord(path: Path, fileId: String): OutboxRecord? = try {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) null
        else json.decodeFromString<OutboxRecord>(Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true))
            .takeIf { it.id == fileId && it.isReadable() }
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
)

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
)

@Serializable
private data class FileRecord(val path: String, val blob: String)

private const val VERSION = 1
private const val RECORD = ".json"
private const val MAX_DRAWS = 32
private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
private val idPattern = Regex("[0-9a-f]{16}")
private val blobPattern = Regex("[0-9a-f]{40}")
private val idRandom = SecureRandom()

private fun randomId(): String = ByteArray(8).also(idRandom::nextBytes).toHexString()

private fun parseSentAt(text: String): OffsetDateTime = OffsetDateTime.parse(text, ISO_OFFSET_DATE_TIME)

/** The rules a record must meet to be read; one that fails them is kept on disk untouched. */
private fun OutboxRecord.isReadable(): Boolean {
    if (version != VERSION || !idPattern.matches(id) || seq < 1) return false
    val q = queued ?: return true
    if (q.files.isEmpty() || q.files[0].path != q.path) return false
    val attempt = q.attempt
    if (q.files.any { !blobPattern.matches(it.blob) } || (attempt != null && !blobPattern.matches(attempt.blob))) return false
    val paths = listOf(q.path, q.renderedPath) + q.files.map { it.path } + listOfNotNull(attempt?.path)
    // The repository root is a valid folder of a profile; every other path must be a proper relative path.
    if (!paths.all(::isSafePath) || (q.layout.folder.isNotEmpty() && !isSafePath(q.layout.folder))) return false
    return try {
        parseSentAt(q.sentAt)
        true
    } catch (_: DateTimeException) {
        false
    }
}

/** Relative, without empty, "." or ".." segments, backslashes or control characters. */
private fun isSafePath(path: String): Boolean =
    path.none { it == '\\' || it.isISOControl() } && path.split('/').none { it.isEmpty() || it == "." || it == ".." }

private fun attributesOf(path: Path): BasicFileAttributes? = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}

private fun deletePath(path: Path): Boolean = try {
    Files.deleteIfExists(path)
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}

private fun deleteTree(path: Path): Boolean = try {
    if (!Files.notExists(path, NOFOLLOW_LINKS)) {
        // walkFileTree does not follow links by default, including at the tree root.
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return CONTINUE
            }
        })
    }
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}
