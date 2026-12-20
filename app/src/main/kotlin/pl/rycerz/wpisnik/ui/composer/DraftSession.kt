package pl.rycerz.wpisnik.ui.composer

import java.time.OffsetDateTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostEdit
import pl.rycerz.wpisnik.core.post.StripPhoto
import pl.rycerz.wpisnik.outbox.SendOutcome
import kotlin.coroutines.CoroutineContext

/** The ticker looks at the editor this often while a session is open; also the shortest gap between its saves. */
internal const val SAVE_INTERVAL_MS = 3_000L

/**
 * The one serial lane for the draft writes of the process: every composer session's outbox calls run on it, one at a
 * time, in the order they were dispatched. It also keeps the writers of cleared sessions that still drain, and every
 * session's load waits for them first, so a later session loads what the earlier ones wrote. No draft id is compared:
 * none can be missing at the wrong moment. [plain] serves only the live check, which is not a draft write; the author
 * write runs on neither: it goes through the application's settings queue.
 *
 * The writers a load waits for are taken when the load is asked for, right after its session was created and before
 * that session can be cleared. So a writer only ever waits for writers that were draining before its own session was
 * created, and the waits cannot form a cycle.
 *
 * Two live sessions of one draft are not supported and do not occur: the app shows one composer at a time, a route
 * leaves only after its close was acknowledged, and a cleared session enters the set here on the main thread before a
 * later session can be created there.
 */
internal open class DraftLane(private val lane: CoroutineDispatcher, private val plainIo: CoroutineDispatcher) :
    CoroutineDispatcher() {
    private val draining = HashSet<Job>()

    /** Blocking work that is not a draft write: the live check. */
    open val plain: CoroutineDispatcher get() = plainIo

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = lane.isDispatchNeeded(context)

    override fun dispatch(context: CoroutineContext, block: Runnable) = lane.dispatch(context, block)

    /** [writer] has accepted its last job and drains; it leaves the set when it has finished, however it ends. */
    fun draining(writer: Job) {
        synchronized(draining) { draining += writer }
        writer.invokeOnCompletion { synchronized(draining) { draining -= writer } }
    }

    /** The writers that drain now. */
    fun drainingNow(): List<Job> = synchronized(draining) { draining.toList() }
}

/** The process's draft lane: one thread of the io dispatcher at a time. The default of ComposerViewModel's io. */
internal val draftLane = DraftLane(Dispatchers.IO.limitedParallelism(1), Dispatchers.IO)

/**
 * The one writer of a composer entry (Decision 2). Every outbox call of the entry runs in [run]'s queue, one after
 * another, each on [io] (in the app the process's [draftLane]); the session owns the draft's [id] and [revision]. Its
 * state is touched only from [scope]'s dispatcher (the main thread). The owner gives a [scope] that outlives it, so the
 * jobs already accepted finish after [finish]. A session's [load] waits for the writers of cleared sessions that still
 * drain (see [DraftLane]).
 *
 * Saving is decided by looking, never by being told. The editor's fields, read through [read] on the main thread, are
 * the truth. While the session is open and saving is not stopped by a failure, a ticker looks every [SAVE_INTERVAL_MS]
 * (counted from the start of the last write): when the fields differ from the last snapshot the store acknowledged (or
 * from the loaded draft before any save), it queues a save job. [flush] decides at once (a job when the fields differ
 * or a write is in flight), [finish] queues its last job, and [close] and [send] are jobs by what they are. A job reads
 * the fields when it starts to run, not when it was queued; when they equal the acknowledged snapshot it writes nothing
 * and is finished. The first meaningful edit of a new draft (text,
 * title or description not blank) is saved at once when [wake] notices it; the ticker covers a missed notice. Without
 * an id nothing is saved until something is authored; with one, every difference is saved, a cleared draft too.
 *
 * A null answer (or a failed discard) stops the automatic saves and every Close or Send asked before it from writing;
 * what is asked after it writes, always under the id the session holds, so a failed first save never leaves a second
 * record. Only a write that the store acknowledges resumes saving ([onRecovered]). After Queued or a confirmed close
 * the session is [over] and writes nothing more.
 */
internal class DraftSession(
    private val outbox: ComposerOutbox,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val read: () -> PostDraft,
    private val onRevision: () -> Unit = {},
    private val onAutoSaveFailed: () -> Unit = {},
    private val onRecovered: () -> Unit = {},
    private val strip: () -> List<StripPhoto> = { emptyList() },
) {
    sealed interface SendResult {
        data object NotSaved : SendResult       // a save failed, this one or one before the Send ran: nothing was sent
        data object Changed : SendResult        // the editor no longer holds the snapshot the Send was for
        data class Answered(val outcome: SendOutcome) : SendResult
    }

    /** NotSaved: the save or the discard failed, or a save failed before the Close ran. The session goes on. */
    enum class CloseResult { Closed, NotSaved }

    /** What a retry does after its save, inside the same job. */
    sealed interface Then {
        data object Stay : Then
        data object Close : Then
        data class Send(val expected: PostDraft, val photos: List<StripPhoto> = emptyList(),
            val dueAt: OffsetDateTime? = null) : Then     // only while the editor still holds [expected]
    }

    sealed interface RetryResult {
        data object NotSaved : RetryResult      // a write or the discard failed
        data object Saved : RetryResult         // saved, or nothing to write; nothing else was asked or done
        data object Closed : RetryResult
        data class Answered(val outcome: SendOutcome) : RetryResult
    }

    private val jobs = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val lane = io as? DraftLane

    var id: String? = null
        private set
    var revision = 0L
        private set
    private var current = PostEdit(PostDraft("", ""), emptyList())
    val snapshot get() = current.draft
    val stripSnapshot get() = current.strip
    var over = false
        private set

    private var started = false
    private var accepting = true
    private var acked = current   // what the store holds for [id], or the loaded draft before any save
    private var automatic = true            // off after a failed write, until a write succeeds
    private var failures = 0                // failed writes so far; what was asked before the newest one does not write
    private var queued = false              // a save job waits in the queue; it looks at the fields when it runs
    private var writing = false
    private var ticker: Job? = null

    private val loop: Job = scope.launch {
        for (job in jobs) if (!over) job()
    }

    /** Runs [job] in the writer's order, after everything asked before it. Nothing is accepted after [finish]. */
    fun run(job: suspend () -> Unit) {
        if (accepting && !over) jobs.trySend(job)
    }

    /**
     * Runs [load] as a job, after the writers of cleared sessions that drain now have finished. They are taken in this
     * call, on the main thread, before the job is queued; the job joins that fixed list.
     */
    fun load(load: suspend () -> Unit) {
        val older = lane?.drainingNow().orEmpty()
        run {
            older.joinAll()
            load()
        }
    }

    /** Revision 0 is [base]: the stored draft of [id], or a new draft when [id] is null. The ticker starts. */
    fun start(id: String?, base: PostDraft) {
        check(!started) { "The session has started" }
        this.id = id
        current = PostEdit(base, strip())
        acked = current
        started = true
        restartTicker()
    }

    /** Reads the editor; a new revision when it differs from the last snapshot taken. */
    fun take(): Boolean {
        if (!started || over) return false
        val now = PostEdit(read(), strip())
        if (now == current) return false
        revision++
        current = now
        onRevision()
        return true
    }

    /** The editor may have changed: take it, and save the first meaningful edit of a new draft at once. */
    fun wake() {
        take()
        if (id == null && !writing && !queued && needsSave()) queueSave()
    }

    /**
     * Decided now: a save job when the fields differ from what the store holds, or when a write is in flight (its
     * answer can change what the store holds). The job reads the fields again when it runs.
     */
    fun flush() {
        if (!started || over || !automatic || queued) return
        take()
        if (writing || needsSave()) queueSave()
    }

    /**
     * The owner is gone: one last save job, then the writer finishes what it accepted and takes nothing more. In the
     * same call the writer enters the lane's set of writers that drain, whatever it holds or knows.
     */
    fun finish() {
        lane?.draining(loop)
        if (!accepting) return
        if (started && !over && automatic) {
            val asked = failures
            jobs.trySend {
                take()
                if (asked == failures && needsSave()) write()
            }
        }
        accepting = false
        stopTicker()
        jobs.close()
    }

    /** One job: an explicit save of the newest fields, then what [then] asks; it runs whole after [finish] too. */
    fun retry(then: Then, done: (RetryResult) -> Unit) = run {
        take()
        val result = when (then) {
            Then.Stay -> if (save()) RetryResult.Saved else RetryResult.NotSaved
            Then.Close -> if (!save()) RetryResult.NotSaved else when (closing()) {
                CloseResult.Closed -> RetryResult.Closed
                CloseResult.NotSaved -> RetryResult.NotSaved
            }
            is Then.Send -> if (snapshot == then.expected && current.strip == then.photos) {
                when (val sent = sending(then.expected, then.dueAt)) {
                    is SendResult.Answered -> RetryResult.Answered(sent.outcome)
                    SendResult.NotSaved, SendResult.Changed -> RetryResult.NotSaved
                }
            } else if (save()) RetryResult.Saved else RetryResult.NotSaved
        }
        done(result)
    }

    /** Saves [expected] and sends that snapshot under the id the save answered, if the editor still holds it. */
    fun send(expected: PostDraft, dueAt: OffsetDateTime? = null, done: (SendResult) -> Unit) {
        val asked = failures
        val photos = current.strip
        run {
            if (asked != failures) return@run done(SendResult.NotSaved)
            take()
            done(if (snapshot != expected || photos != current.strip) SendResult.Changed else sending(expected, dueAt))
        }
    }

    /** A camera app can outlive this process. Hand it off only after the current draft is on disk. */
    fun beforePicker(done: (Boolean) -> Unit) {
        val asked = failures
        run {
            take()
            done(automatic && asked == failures && if (outbox.opened != null && id == null) write() != null else save())
        }
    }

    /** Discards an empty draft (Decision 8), else saves the newest fields and attachments. */
    fun close(done: (CloseResult) -> Unit) {
        val asked = failures
        run {
            if (asked != failures) return@run done(CloseResult.NotSaved)
            take()
            done(closing())
        }
    }

    private suspend fun sending(expected: PostDraft, dueAt: OffsetDateTime?): SendResult {
        val saved = write() ?: return SendResult.NotSaved      // always written before a Send (rule 4)
        val outcome = withContext(io) { outbox.send(saved, expected, dueAt) }
        if (outcome is SendOutcome.Queued) end()
        return SendResult.Answered(outcome)
    }

    private suspend fun closing(): CloseResult {
        if (outbox.opened?.let { current == it.initial } ?: !snapshot.meaningful()) {
            val target = id
            if (target != null && !withContext(io) { outbox.discard(target) }) {
                failed()
                return CloseResult.NotSaved
            }
        } else if (!save()) {
            return CloseResult.NotSaved
        }
        end()
        return CloseResult.Closed
    }

    /** The fields last taken differ from what the store holds, and saving them may run on its own. */
    private fun needsSave() =
        started && !over && automatic && current != acked && (outbox.opened != null || id != null || snapshot.meaningful())

    private fun queueSave() {
        queued = true
        val asked = failures
        run {
            queued = false
            if (asked != failures) return@run
            take()
            if (needsSave() && write() == null) onAutoSaveFailed()
        }
    }

    private fun tick() {
        if (queued || !automatic) return
        take()
        if (needsSave()) queueSave()
    }

    /** An explicit save of the fields last taken; true also when nothing needs writing (which is no recovery). */
    private suspend fun save(): Boolean {
        if (outbox.opened != null) {
            if (current == acked) return true
        } else if (if (id == null) !snapshot.meaningful() else current == acked) return true
        return write() != null
    }

    /** One saveDraft of the fields last taken, under the session's id. Null: not saved. */
    private suspend fun write(): String? {
        val draft = current
        val target = id
        restartTicker()
        writing = true
        val saved = withContext(io) {
            if (outbox.opened == null) outbox.saveDraft(target, draft.draft) else outbox.saveEdit(target, draft)
        }
        writing = false
        if (saved == null) {
            failed()
            return null
        }
        id = saved
        acked = draft
        if (!automatic) {
            automatic = true
            onRecovered()
        }
        return saved
    }

    private fun failed() {
        automatic = false
        failures++
    }

    private fun restartTicker() {
        stopTicker()
        if (!accepting || over) return
        ticker = scope.launch {
            while (true) {
                delay(SAVE_INTERVAL_MS)
                tick()
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun end() {
        over = true
        id = null
        accepting = false
        stopTicker()
        jobs.close()
    }
}

/** Inline photos are already represented in the text. A strip photo is also authored content. */
internal fun PostDraft.meaningful(): Boolean =
    text.isNotBlank() || !title.isNullOrBlank() || !description.isNullOrBlank() || photos.any { it.placement == null }
