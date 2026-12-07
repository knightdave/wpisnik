package pl.rycerz.wpisnik.ui.composer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.outbox.SendOutcome

/** At most one automatic save per this many milliseconds while the revision moves (Decision 2). */
internal const val SAVE_INTERVAL_MS = 3_000L

/**
 * The one writer of a composer entry (Decision 2). Every outbox call of the entry runs in [run]'s queue, one after
 * another, each on [io]; the session owns the draft's [id] and [revision]. Its state is touched only from [scope]'s
 * dispatcher (the main thread). The owner gives a [scope] that outlives it, so the writes already accepted finish
 * after [finish].
 *
 * The editor's fields are the truth: the session reads them through [read] whenever it decides or writes (the end of
 * the interval, [flush], [finish], [close], [send], [retry] and the answer of every save), and a revision exists
 * whenever they differ from the last snapshot it took. [wake] only says that they may have changed.
 *
 * Saves: the first meaningful edit (text, title or description not blank) at once; once the draft has an id, every
 * newer revision, a cleared one too. Then at most one per [SAVE_INTERVAL_MS] while the revision moves, and [flush] as
 * soon as the queue allows. A save writes the newest revision when it starts and never one that is already saved, so
 * an older snapshot never follows a newer one. A null answer (or a failed discard) stops the automatic saves until a
 * save succeeds, and every Close or Send asked before it does not write either; only what is asked after it saves,
 * always under the id the session holds, so a failed first save never leaves a second record. After Queued or a
 * confirmed close the session is [over] and writes nothing more.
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

    private val jobs = Channel<suspend () -> Unit>(Channel.UNLIMITED)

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
    private var savedRevision = 0L
    private var automatic = true        // off after a failed write, until a save succeeds
    private var failures = 0            // failed writes so far; what was asked before the newest one does not write
    private var queued = false          // an automatic save waits in the queue
    private var flushWanted = false     // the next save does not wait for the interval
    private var cooling: Job? = null

    init {
        scope.launch {
            for (job in jobs) if (!over) job()
        }
    }

    /** Runs [job] in the writer's order, after everything asked before it. Nothing is accepted after [finish]. */
    fun run(job: suspend () -> Unit) {
        if (accepting && !over) jobs.trySend(job)
    }

    /** Revision 0 is [base]: the stored draft of [id], or a new draft when [id] is null. */
    fun start(id: String?, base: PostDraft) {
        check(!started) { "The session has started" }
        this.id = id
        snapshot = base
        started = true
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

    /** The editor may have changed: take it and keep the cadence. */
    fun wake() = schedule()

    /** Saves the newest revision as soon as the queue allows, unless automatic saves have stopped. */
    fun flush() {
        if (!started || over || !automatic) return
        flushWanted = true
        schedule()
    }

    /** The owner is gone: one last flush, then the writer finishes what it accepted and takes nothing more. */
    fun finish() {
        if (!accepting) return
        if (started && !over && automatic) {
            val asked = failures
            jobs.trySend {
                take()
                if (asked == failures && wantsSave()) write()
            }
        }
        accepting = false
        stopInterval()
        jobs.close()
    }

    /** One explicit save of the newest revision, also after automatic saves stopped; they resume when it succeeds. */
    fun retry(done: (Boolean) -> Unit) = run {
        take()
        val saved = save()
        if (saved) resume()                     // also when nothing needed writing
        done(saved)
    }

    /** Saves [expected] and sends that snapshot under the id the save answered, if the editor still holds it. */
    fun send(expected: PostDraft, done: (SendResult) -> Unit) {
        val asked = failures
        run {
            if (asked != failures) return@run done(SendResult.NotSaved)
            take()
            if (snapshot != expected) return@run done(SendResult.Changed)
            val saved = write() ?: return@run done(SendResult.NotSaved)
            val outcome = withContext(io) { outbox.send(saved, expected) }
            if (outcome is SendOutcome.Queued) end()
            done(SendResult.Answered(outcome))
        }
    }

    /** Discards a draft with text, title and description all blank (Decision 8), else saves the newest revision. */
    fun close(done: (CloseResult) -> Unit) {
        val asked = failures
        run {
            if (asked != failures) return@run done(CloseResult.NotSaved)
            take()
            if (!snapshot.meaningful()) {
                val target = id
                if (target != null && !withContext(io) { outbox.discard(target) }) {
                    failed()
                    return@run done(CloseResult.NotSaved)
                }
            } else if (!save()) {
                return@run done(CloseResult.NotSaved)
            }
            end()
            done(CloseResult.Closed)
        }
    }

    private fun wantsSave() =
        started && !over && automatic && revision > savedRevision && (id != null || snapshot.meaningful())

    private fun schedule() {
        take()
        if (queued || !accepting || !wantsSave() || (cooling != null && !flushWanted)) return
        queued = true
        val asked = failures
        run { automaticSave(asked) }
    }

    private suspend fun automaticSave(asked: Int) {
        queued = false
        if (asked != failures) return
        take()
        if (!wantsSave()) {
            if (revision <= savedRevision) flushWanted = false
            return
        }
        flushWanted = false
        if (write() == null) onAutoSaveFailed()
    }

    /** An explicit save of the newest revision taken; true also when nothing needs writing. */
    private suspend fun save(): Boolean {
        if (if (id == null) !snapshot.meaningful() else revision <= savedRevision) return true
        return write() != null
    }

    /** One saveDraft of the newest snapshot under the session's id. Null: not saved. */
    private suspend fun write(): String? {
        val draft = snapshot
        val written = revision
        val target = id
        startInterval()
        val saved = withContext(io) { outbox.saveDraft(target, draft) }
        if (saved == null) {
            failed()
            return null
        }
        id = saved
        savedRevision = written
        resume()
        schedule()                              // the editor may have moved on while the write ran
        return saved
    }

    private fun failed() {
        automatic = false
        failures++
    }

    private fun resume() {
        if (automatic) return
        automatic = true
        onRecovered()
    }

    private fun startInterval() {
        stopInterval()
        if (!accepting) return
        cooling = scope.launch {
            delay(SAVE_INTERVAL_MS)
            cooling = null
            schedule()
        }
    }

    private fun stopInterval() {
        cooling?.cancel()
        cooling = null
    }

    private fun end() {
        over = true
        id = null
        accepting = false
        stopInterval()
        jobs.close()
    }
}

/** Something authored: a draft whose text, title and description are all blank is not kept (Decision 8). */
internal fun PostDraft.meaningful(): Boolean =
    text.isNotBlank() || !title.isNullOrBlank() || !description.isNullOrBlank()
