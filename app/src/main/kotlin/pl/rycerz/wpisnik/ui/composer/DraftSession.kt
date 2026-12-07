package pl.rycerz.wpisnik.ui.composer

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
import pl.rycerz.wpisnik.outbox.SendOutcome
import kotlin.coroutines.CoroutineContext

/** The ticker looks at the editor this often while a session is open; also the shortest gap between its saves. */
internal const val SAVE_INTERVAL_MS = 3_000L

/**
 * The one serial lane for the draft writes of the process: every composer session's outbox calls run on it, one at a
 * time, in the order they were dispatched. It also remembers the sessions that still drain after their view model was
 * cleared, so that a newer session for the same draft loads only after their accepted writes. The author write does not
 * belong here; it runs on [plain].
 */
internal open class DraftLane(private val lane: CoroutineDispatcher, private val plainIo: CoroutineDispatcher) :
    CoroutineDispatcher() {
    private val draining = HashMap<String, MutableSet<Job>>()

    /** Blocking work that is not a draft write. */
    open val plain: CoroutineDispatcher get() = plainIo

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = lane.isDispatchNeeded(context)

    override fun dispatch(context: CoroutineContext, block: Runnable) = lane.dispatch(context, block)

    /** [writer] still has accepted writes for the draft [id]. */
    fun draining(id: String, writer: Job) {
        synchronized(draining) { draining.getOrPut(id) { HashSet() } += writer }
        writer.invokeOnCompletion {
            synchronized(draining) {
                val writers = draining[id] ?: return@synchronized
                writers -= writer
                if (writers.isEmpty()) draining -= id
            }
        }
    }

    /** Returns once no older session has accepted writes for the draft [id] left. */
    suspend fun awaitDrained(id: String) {
        val writers = synchronized(draining) { draining[id]?.toList() } ?: return
        writers.joinAll()
    }
}

/** The process's draft lane: one thread of the io dispatcher at a time. The default of ComposerViewModel's io. */
internal val draftLane = DraftLane(Dispatchers.IO.limitedParallelism(1), Dispatchers.IO)

/**
 * The one writer of a composer entry (Decision 2). Every outbox call of the entry runs in [run]'s queue, one after
 * another, each on [io] (in the app the process's [draftLane]); the session owns the draft's [id] and [revision]. Its
 * state is touched only from [scope]'s dispatcher (the main thread). The owner gives a [scope] that outlives it, so the
 * jobs already accepted finish after [finish].
 *
 * Saving is decided by looking, never by being told. The editor's fields, read through [read] on the main thread, are
 * the truth. While the session is open and saving is not stopped by a failure, a ticker looks every [SAVE_INTERVAL_MS]
 * (counted from the start of the last write): when the fields differ from the last snapshot the store acknowledged (or
 * from the loaded draft before any save), it queues a save job. [flush] and [finish] queue one at once, and so do
 * [close] and [send] by what they are. A job reads the fields when it starts to run, not when it was queued; when they
 * equal the acknowledged snapshot it writes nothing and is finished. The first meaningful edit of a new draft (text,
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
        data class Send(val expected: PostDraft) : Then     // only while the editor still holds [expected]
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
    var snapshot = PostDraft("", "")
        private set
    var over = false
        private set

    private var started = false
    private var accepting = true
    private var acked = PostDraft("", "")   // what the store holds for [id], or the loaded draft before any save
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

    /** Revision 0 is [base]: the stored draft of [id], or a new draft when [id] is null. The ticker starts. */
    fun start(id: String?, base: PostDraft) {
        check(!started) { "The session has started" }
        this.id = id
        snapshot = base
        acked = base
        started = true
        restartTicker()
    }

    /** Reads the editor; a new revision when it differs from the last snapshot taken. */
    fun take(): Boolean {
        if (!started || over) return false
        val now = read()
        if (now == snapshot) return false
        revision++
        snapshot = now
        onRevision()
        return true
    }

    /** The editor may have changed: take it, and save the first meaningful edit of a new draft at once. */
    fun wake() {
        take()
        if (id == null && !writing && !queued && needsSave()) queueSave()
    }

    /** A save job now, without waiting for the ticker, unless saving is stopped. */
    fun flush() {
        if (!started || over || !automatic || queued) return
        queueSave()
    }

    /** The owner is gone: one last save job, then the writer finishes what it accepted and takes nothing more. */
    fun finish() {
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
        id?.let { lane?.draining(it, loop) }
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
            is Then.Send -> if (snapshot == then.expected) {
                when (val sent = sending(then.expected)) {
                    is SendResult.Answered -> RetryResult.Answered(sent.outcome)
                    SendResult.NotSaved, SendResult.Changed -> RetryResult.NotSaved
                }
            } else if (save()) RetryResult.Saved else RetryResult.NotSaved
        }
        done(result)
    }

    /** Saves [expected] and sends that snapshot under the id the save answered, if the editor still holds it. */
    fun send(expected: PostDraft, done: (SendResult) -> Unit) {
        val asked = failures
        run {
            if (asked != failures) return@run done(SendResult.NotSaved)
            take()
            done(if (snapshot != expected) SendResult.Changed else sending(expected))
        }
    }

    /** Discards a draft with text, title and description all blank (Decision 8), else saves the newest fields. */
    fun close(done: (CloseResult) -> Unit) {
        val asked = failures
        run {
            if (asked != failures) return@run done(CloseResult.NotSaved)
            take()
            done(closing())
        }
    }

    private suspend fun sending(expected: PostDraft): SendResult {
        val saved = write() ?: return SendResult.NotSaved      // always written before a Send (rule 4)
        val outcome = withContext(io) { outbox.send(saved, expected) }
        if (outcome is SendOutcome.Queued) end()
        return SendResult.Answered(outcome)
    }

    private suspend fun closing(): CloseResult {
        if (!snapshot.meaningful()) {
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
        started && !over && automatic && snapshot != acked && (id != null || snapshot.meaningful())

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
        if (if (id == null) !snapshot.meaningful() else snapshot == acked) return true
        return write() != null
    }

    /** One saveDraft of the fields last taken, under the session's id. Null: not saved. */
    private suspend fun write(): String? {
        val draft = snapshot
        val target = id
        restartTicker()
        writing = true
        val saved = withContext(io) { outbox.saveDraft(target, draft) }
        writing = false
        if (saved == null) {
            failed()
            return null
        }
        if (target == null && !accepting) lane?.draining(saved, loop)   // a draining session learns its id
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

/** Something authored: a draft whose text, title and description are all blank is not kept (Decision 8). */
internal fun PostDraft.meaningful(): Boolean =
    text.isNotBlank() || !title.isNullOrBlank() || !description.isNullOrBlank()
