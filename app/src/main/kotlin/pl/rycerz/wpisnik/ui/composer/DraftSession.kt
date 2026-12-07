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
 * dispatcher (the main thread), so a snapshot always holds the fields of one revision.
 *
 * Saves: the first meaningful edit (text, title or description not blank) at once, then at most one per
 * [SAVE_INTERVAL_MS] while the revision moves, and [flush] at once. A save takes the newest revision when it starts and
 * never writes one that is already saved, so an older snapshot never follows a newer one. A null answer stops the
 * automatic saves until a save succeeds; only explicit operations ([retry], [send], [close]) save then, always under
 * the id the session holds, so a failed first save never leaves a second record. After Queued or a confirmed close
 * the session is [over] and writes nothing more.
 */
internal class DraftSession(
    private val outbox: ComposerOutbox,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val onAutoSaveFailed: () -> Unit = {},
    private val onRecovered: () -> Unit = {},
) {
    sealed interface SendResult {
        data object NotSaved : SendResult                       // saveDraft answered null; nothing was sent
        data class Answered(val outcome: SendOutcome) : SendResult
    }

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
    private var savedRevision = 0L
    private var automatic = true
    private var queued = false
    private var cooling: Job? = null

    init {
        scope.launch {
            for (job in jobs) if (!over) job()
        }
    }

    /** Runs [job] in the writer's order, after everything asked before it. Nothing runs once the session is over. */
    fun run(job: suspend () -> Unit) {
        if (!over) jobs.trySend(job)
    }

    /** Revision 0 is [base]: the stored draft of [id], or a new draft when [id] is null. */
    fun start(id: String?, base: PostDraft) {
        check(!started) { "The session has started" }
        this.id = id
        snapshot = base
        started = true
    }

    /** A new revision when [draft] differs from the newest snapshot. */
    fun edit(draft: PostDraft) {
        if (!started || over || draft == snapshot) return
        revision++
        snapshot = draft
        schedule()
    }

    /** Saves the newest revision now, unless automatic saves have stopped. */
    fun flush() {
        if (queued || !wantsSave()) return
        queued = true
        run(::automaticSave)
    }

    /** One explicit save of the newest revision, also after automatic saves stopped; they resume when it succeeds. */
    fun retry(done: (Boolean) -> Unit) = run {
        if (id == null && !snapshot.meaningful()) {
            resume()                // nothing to keep yet: the next meaningful edit tries again
            done(true)
        } else {
            done(save())
        }
    }

    /** Saves the newest snapshot and sends that snapshot under the id the save answered. */
    fun send(done: (SendResult) -> Unit) = run {
        val draft = snapshot
        val saved = write(draft) ?: return@run done(SendResult.NotSaved)
        val outcome = withContext(io) { outbox.send(saved, draft) }
        if (outcome is SendOutcome.Queued) end()
        done(SendResult.Answered(outcome))
    }

    /** Discards a draft with text, title and description all blank (Decision 8), else saves the newest revision. */
    fun close(done: (CloseResult) -> Unit) = run {
        val draft = snapshot
        if (!draft.meaningful()) {
            id?.let { withContext(io) { outbox.discard(it) } }
        } else if (!save()) {
            return@run done(CloseResult.NotSaved)
        }
        end()
        done(CloseResult.Closed)
    }

    private fun wantsSave() =
        started && !over && automatic && revision > savedRevision && (id != null || snapshot.meaningful())

    private fun schedule() {
        if (queued || cooling != null || !wantsSave()) return
        queued = true
        run(::automaticSave)
    }

    private suspend fun automaticSave() {
        queued = false
        if (wantsSave() && !save()) onAutoSaveFailed()
    }

    /** The newest revision, unless it is saved already; a new draft only once something is authored. */
    private suspend fun save(): Boolean {
        val draft = snapshot
        if (if (id == null) !draft.meaningful() else revision <= savedRevision) return true
        return write(draft) != null
    }

    /** One saveDraft of [draft], the newest revision, under the session's id. Null: not saved. */
    private suspend fun write(draft: PostDraft): String? {
        val written = revision
        val target = id
        startInterval()
        val saved = withContext(io) { outbox.saveDraft(target, draft) }
        if (saved == null) {
            automatic = false
            return null
        }
        id = saved
        savedRevision = written
        resume()
        return saved
    }

    private fun resume() {
        if (automatic) return
        automatic = true
        onRecovered()
    }

    private fun startInterval() {
        cooling?.cancel()
        cooling = scope.launch {
            delay(SAVE_INTERVAL_MS)
            cooling = null
            schedule()
        }
    }

    private fun end() {
        over = true
        id = null
        cooling?.cancel()
        cooling = null
        jobs.close()
    }
}

/** Something authored: a draft whose text, title and description are all blank is not kept (Decision 8). */
internal fun PostDraft.meaningful(): Boolean =
    text.isNotBlank() || !title.isNullOrBlank() || !description.isNullOrBlank()
